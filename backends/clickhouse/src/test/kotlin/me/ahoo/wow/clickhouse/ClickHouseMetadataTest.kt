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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.GenericRecord
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.clickhouse.sink.CatalogRowFreshness
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkRestoreCheck
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture

/** Contract tests for [ClickHouseMetadata] SQL, profile-hardening settings, row decoders, and local-table resolution. */
class ClickHouseMetadataTest {
    private fun serverSettingsOf(settings: QuerySettings): Map<String, Any> =
        settings.allSettings.mapKeys { it.key.substringAfterLast("clickhouse_setting_") }

    @Test
    fun `querySettings carries metadata READ_SETTINGS without table filters, while catalog protocol adds them`() {
        val expectedReadSettings = FinalReads.BASE + mapOf(
            "final" to "0",
            "additional_result_filter" to "",
        )
        ClickHouseMetadata.READ_SETTINGS.assert()
            .isEqualTo(expectedReadSettings)
            .doesNotContainKey("use_skip_indexes_if_final")
            .doesNotContainKey("do_not_merge_across_partitions_select_final")
            .doesNotContainKey("optimize_move_to_prewhere_if_final")
            .doesNotContainKey("additional_table_filters")
            .doesNotContainKey("output_format_json_named_tuples_as_objects")
        FinalReads.SETTINGS.assert()
            .containsAllEntriesOf(FinalReads.BASE)
            .containsEntry("use_skip_indexes_if_final", "0")
            .containsEntry("do_not_merge_across_partitions_select_final", "0")
            .containsEntry("optimize_move_to_prewhere_if_final", "0")
            .hasSize(FinalReads.BASE.size + 3)
        ClickHouseCatalogProtocol.READ_SETTINGS.assert()
            .containsAllEntriesOf(ClickHouseMetadata.READ_SETTINGS)
            .containsEntry("additional_table_filters", "{}")
            .containsEntry("output_format_json_named_tuples_as_objects", "1")

        val plain = ClickHouseMetadata.querySettings()
        plain.format.assert().isNull()
        serverSettingsOf(plain).assert().containsAllEntriesOf(ClickHouseMetadata.READ_SETTINGS)

        val json = ClickHouseMetadata.querySettings(ClickHouseFormat.JSONEachRow)
        json.format.assert().isEqualTo(ClickHouseFormat.JSONEachRow)
        serverSettingsOf(json).assert().containsAllEntriesOf(ClickHouseMetadata.READ_SETTINGS)

        val catalogSettings = ClickHouseCatalogProtocol.querySettings()
        catalogSettings.format.assert().isNull()
        serverSettingsOf(catalogSettings).assert().containsAllEntriesOf(ClickHouseCatalogProtocol.READ_SETTINGS)

        ClickHouseMetadata.tableParams("analytics", "orders").assert()
            .isEqualTo(mapOf("database" to "analytics", "table" to "orders"))
        ClickHouseMetadata.tablesParams("analytics", linkedSetOf("a", "b")).assert()
            .isEqualTo(mapOf("database" to "analytics", "names" to listOf("a", "b")))
    }

    @Test
    fun `every read the sink decides by takes no stale replica, and no other read is held to that`() {
        FinalReads.FRESH_REPLICA_SETTINGS.assert().isEqualTo(
            mapOf(
                "max_replica_delay_for_distributed_queries" to "1",
                "fallback_to_stale_replicas_for_distributed_queries" to "0",
            ),
        )
        listOf(
            ClientStatements.STATE_QUERY_SETTINGS,
            ClickHouseSinkRestoreCheck.RESTORE_CHECK_SETTINGS,
            ClickHouseSinkRestoreCheck.settingsOf(5),
        ).forEach { it.assert().containsAllEntriesOf(FinalReads.FRESH_REPLICA_SETTINGS) }
        listOf(FinalReads.SETTINGS, ClickHouseMetadata.READ_SETTINGS).forEach {
            it.assert().doesNotContainKeys(*FinalReads.FRESH_REPLICA_SETTINGS.keys.toTypedArray())
        }
    }

    @Test
    fun `the listing of the tables views read should leave out none, and say what each view selects`() {
        ClickHouseMetadata.SPREAD_TABLES_SQL.assert()
            .contains("WHERE database IN {databases:Array(String)} ORDER BY")
            .contains("if(engine IN ('View', 'MaterializedView'), as_select, '') AS as_select")
            .contains("if(engine = 'MaterializedView', create_table_query, '') AS create_table_query")
    }

    @Test
    fun `decoders parse detailed columns, plain columns, and local table metadata`() {
        val storedRecord = mockk<GenericRecord> {
            every { getString("name") } returns "id"
            every { getString("type") } returns "String"
            every { getString("default_kind") } returns ""
            every { getString("comment") } returns "ignored"
        }
        ClickHouseMetadata.decodeDetailedColumn(storedRecord).assert().isEqualTo(ClickHouseColumn("id", "String", null))

        val computedRecord = mockk<GenericRecord> {
            every { getString("name") } returns "total"
            every { getString("type") } returns "Decimal(76, 38)"
            every { getString("default_kind") } returns "MATERIALIZED"
            every { getString("comment") } returns "wow:abcd"
        }
        ClickHouseMetadata.decodeDetailedColumn(computedRecord).assert()
            .isEqualTo(ClickHouseColumn("total", "Decimal(76, 38)", "wow:abcd"))

        ClickHouseMetadata.decodeColumn(WowJson.mapper.readTree("""{"name":"tenant_id","type":"String"}""")).assert()
            .isEqualTo(ClickHouseColumn("tenant_id", "String"))
        ClickHouseMetadata.decodeLocalMeta(
            WowJson.mapper.readTree("""{"engine":"ReplacingMergeTree","sorting_key":"tenant_id, id"}"""),
        ).assert().isEqualTo(ClickHouseMetadata.LocalTableMeta("ReplacingMergeTree", "tenant_id, id"))
        ClickHouseMetadata.decodeLocalMeta(
            WowJson.mapper.readTree("""{"engine":"MergeTree"}"""),
        ).assert().isEqualTo(ClickHouseMetadata.LocalTableMeta("MergeTree", ""))
    }

    @Test
    fun `resolveLocalTarget and resolveReadVerdict resolve currentDatabase and fail closed on empty database`(): Unit =
        runBlocking {
            val seen = mutableListOf<Pair<String, String>>()
            val resolved = ClickHouseMetadata.resolveReadVerdict(
                database = "shop",
                engine = "Distributed",
                engineFull = "Distributed('c', currentDatabase(), 'orders_local', sipHash64(tenant_id, id))",
            ) { localDb, localTable ->
                seen += localDb to localTable
                ClickHouseMetadata.LocalTableMeta("ReplicatedReplacingMergeTree", "tenant_id, id")
            }
            resolved.assert().isEqualTo(DistributedFinal.Verdict.Final)
            seen.assert().containsExactly("shop" to "orders_local")

            // Empty database '' means the cluster's default database, so verdicts must fail closed without lookup.
            var called = false
            ClickHouseMetadata.resolveReadVerdict(
                database = "shop",
                engine = "Distributed",
                engineFull = "Distributed('c', '', 'orders_local', sipHash64(tenant_id, id))",
            ) { _, _ ->
                called = true
                ClickHouseMetadata.LocalTableMeta("MergeTree", "id")
            }.assert().isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
            called.assert().isFalse()

            // Non-Distributed tables do not invoke lookup.
            ClickHouseMetadata.resolveReadVerdict("shop", "MergeTree", "MergeTree()") { _, _ ->
                called = true
                null
            }.assert().isEqualTo(DistributedFinal.Verdict.Direct)
            called.assert().isFalse()

            // Malformed Distributed definition fails closed without calling lookup.
            ClickHouseMetadata.resolveReadVerdict(
                database = "shop",
                engine = "Distributed",
                engineFull = "Distributed('c', concat('a','b'), 't', id)",
            ) { _, _ ->
                called = true
                null
            }.assert().isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
            called.assert().isFalse()
        }

    @Test
    fun `ClientStatements applies READ_SETTINGS on every single and batched metadata query`(): Unit = runBlocking {
        val capturedSql = mutableListOf<String>()
        val capturedSettings = mutableListOf<QuerySettings>()
        val sinkClient = mockk<Client>()
        val distSnapshotRow = mockk<GenericRecord> {
            every { getString("name") } returns "orders_dist"
            every { getString("uuid") } returns "00000000-0000-0000-0000-000000000001"
            every { getString("comment") } returns ""
            every { getString("engine") } returns "Distributed"
            every { getString("engine_full") } returns "Distributed('c', 'local_db', 'orders_local', sipHash64(id))"
            every { getString("sorting_key") } returns ""
            every { getString("partition_key") } returns ""
            every { getString("as_select") } returns ""
            every { getString("create_table_query") } returns ""
        }
        val localRow = mockk<GenericRecord> {
            every { getString("name") } returns "orders_local"
            every { getString("engine") } returns "ReplacingMergeTree"
            every { getString("engine_full") } returns "ReplacingMergeTree(version)"
            every { getString("sorting_key") } returns "id"
            every { getString("partition_key") } returns ""
        }
        every {
            sinkClient.queryAll(capture(capturedSql), any<Map<String, Any>>(), capture(capturedSettings))
        } answers {
            when (firstArg<String>()) {
                ClickHouseMetadata.BATCH_SNAPSHOT_TABLES_SQL -> listOf(distSnapshotRow)
                ClickHouseMetadata.BATCH_TABLE_STORAGE_SQL -> listOf(localRow)
                else -> emptyList()
            }
        }

        val statements = ClientStatements(sinkClient, dispatcher = Dispatchers.Unconfined)
        val snap = statements.snapshot("analytics", listOf("orders_dist"))
        checkNotNull(snap.engine("orders_dist")).engine.assert().isEqualTo("ReplacingMergeTree")

        capturedSql.assert().containsExactly(
            ClickHouseMetadata.BATCH_SNAPSHOT_TABLES_SQL,
            ClickHouseMetadata.BATCH_TABLE_STORAGE_SQL,
            ClickHouseMetadata.BATCH_COLUMNS_SQL,
        )
        capturedSettings.size.assert().isEqualTo(3)
        capturedSettings.forEach { settings ->
            serverSettingsOf(settings).assert()
                .containsAllEntriesOf(ClickHouseMetadata.READ_SETTINGS)
                .doesNotContainKey("additional_table_filters")
        }
    }

    @Test
    fun `ClientStatements catalogFreshness applies catalog READ_SETTINGS and decodes freshness rows`(): Unit =
        runBlocking {
            val capturedSql = mutableListOf<String>()
            val capturedSettings = mutableListOf<QuerySettings>()
            val sinkClient = mockk<Client>()
            val freshnessRow = mockk<GenericRecord> {
                every { getString("table") } returns "orders_dist"
                every { getLong("format") } returns 1L
                every { getString("table_uuid") } returns "00000000-0000-0000-0000-000000000001"
                every { getString("fingerprint") } returns "fp-1"
                every { getLong("age_ms") } returns 12_345L
            }
            val freshnessSql = ClickHouseCatalogProtocol.catalogFreshnessSql("analytics")
            every {
                sinkClient.queryAll(capture(capturedSql), any<Map<String, Any>>(), capture(capturedSettings))
            } returns listOf(freshnessRow)

            val statements = ClientStatements(sinkClient, dispatcher = Dispatchers.Unconfined)
            statements.catalogFreshness("analytics", emptyList()).assert().isEmpty()
            capturedSql.assert().isEmpty()

            statements.catalogFreshness("analytics", listOf("orders_dist")).assert().containsExactly(
                CatalogRowFreshness(
                    table = "orders_dist",
                    format = 1L,
                    tableUuid = "00000000-0000-0000-0000-000000000001",
                    fingerprint = "fp-1",
                    ageMs = 12_345L,
                ),
            )
            capturedSql.assert().containsExactly(freshnessSql)
            serverSettingsOf(capturedSettings.single()).assert()
                .containsAllEntriesOf(ClickHouseCatalogProtocol.READ_SETTINGS)
        }

    @Test
    fun `ClickHouseExecutor applies READ_SETTINGS on serverVersion and table metadata queries`(): Unit = runBlocking {
        val executorSettings = mutableListOf<QuerySettings>()
        val queryClient = mockk<Client>()
        every { queryClient.query(any<String>(), any<Map<String, Any>>(), capture(executorSettings)) } answers {
            val sql = firstArg<String>()
            val body = when (sql) {
                ClickHouseServerVersion.VERSION_QUERY -> """{"version":"25.3.14.14"}"""
                ClickHouseMetadata.TABLE_ENGINE_SQL ->
                    """{"engine":"Distributed","engine_full":"Distributed('c', currentDatabase(), 'orders_local', sipHash64(id))"}"""
                ClickHouseMetadata.LOCAL_ENGINE_SQL ->
                    """{"engine":"ReplacingMergeTree","sorting_key":"id"}"""
                ClickHouseMetadata.COLUMNS_SQL ->
                    """{"name":"id","type":"String"}"""
                else -> error("Unexpected SQL: $sql")
            }
            val response = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream("$body\n".toByteArray(Charsets.UTF_8))
            }
            CompletableFuture.completedFuture(response)
        }
        val executor = ClickHouseExecutor(queryClient, dispatcher = Dispatchers.Unconfined)
        executor.serverVersion().assert().isEqualTo("25.3.14.14")
        val table = (executor.lookupTable("shop", "orders") as ObjectLookup.Present).value
        table.supportsFinal.assert().isTrue()
        table.columns.keys.assert().containsExactly("id")
        executorSettings.size.assert().isEqualTo(4)
        executorSettings.forEach { settings ->
            serverSettingsOf(settings).assert()
                .containsAllEntriesOf(ClickHouseMetadata.READ_SETTINGS)
                .doesNotContainKey("additional_table_filters")
        }
    }
}
