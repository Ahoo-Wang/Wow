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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class ClickHouseCatalogProtocolTest {
    @Test
    fun `READ_SETTINGS hardens overflow modes, query cache, final, limits, and named tuples`() {
        val settings = ClickHouseCatalogProtocol.READ_SETTINGS
        settings["read_overflow_mode"].assert().isEqualTo("throw")
        settings["timeout_overflow_mode_leaf"].assert().isEqualTo("throw")
        settings["use_query_cache"].assert().isEqualTo("0")
        settings["final"].assert().isEqualTo("0")
        settings["limit"].assert().isEqualTo("0")
        settings["offset"].assert().isEqualTo("0")
        settings["additional_table_filters"].assert().isEqualTo("{}")
        settings["additional_result_filter"].assert().isEqualTo("")
        settings["output_format_json_named_tuples_as_objects"].assert().isEqualTo("1")
    }

    @Test
    fun `catalogRowsSql and catalogChangesSql deduplicate per writer without FINAL`() {
        val rowsSql = ClickHouseCatalogProtocol.catalogRowsSql("analytics")
        rowsSql.assert()
            .contains("FROM `analytics`.wow_catalog")
            .contains("LIMIT 1 BY `table`, fingerprint, writer")
            .contains("access = 'default', access = ''")
            .contains("format")
            .doesNotContain("WHERE format = 1")
            .contains(ClickHouseCatalog.DECLARED_PATHS)
            .contains(ClickHouseCatalog.ACCESS_ATTRIBUTES)
            .contains(ClickHouseCatalog.ACCESS_POLICY_MODE)
            .contains(ClickHouseCatalog.ACCESS_POLICY_DIGEST)
            .contains(ClickHouseCatalog.ACCESS_POLICY_RULE)
            .contains(ClickHouseCatalog.PATH_TYPES)
            .contains("CAST(event_revisions AS Array(Tuple(String, UInt32))) AS event_revisions")
            .doesNotContain(" FINAL ")

        val rowsByUuidSql = ClickHouseCatalogProtocol.catalogRowsByUuidSql("analytics")
        rowsByUuidSql.assert()
            .contains("FROM `analytics`.wow_catalog")
            .contains("LIMIT 1 BY `table`, fingerprint, writer")
            .contains("format")
            .doesNotContain("WHERE format = 1")
            .contains("CAST(event_revisions AS Array(Tuple(String, UInt32))) AS event_revisions")
            .contains("c.table_uuid != toUUID('${ClickHouseCatalogProtocol.NO_UUID}')")
            .contains("c.table_uuid = toUUID({table_uuid:String})")
            .doesNotContain("system.tables")
            .doesNotContain(" FINAL ")

        val changesSql = ClickHouseCatalogProtocol.catalogChangesSql("analytics")
        changesSql.assert()
            .contains("FROM `analytics`.wow_catalog")
            .contains("LIMIT 1 BY `table`, fingerprint, writer")
            .contains("c.format")
            .contains("GROUP BY `table`")
            .contains("UNION ALL")
            .contains("GROUP BY c.table_uuid")
            .contains("countDistinct(c.`table`)")
            // The digest of a table's one latest row; a reader computes the same from the row it adopted.
            .contains(
                "if(count() = 1, lower(hex(SHA256(concat(any(c.writer), '\\0', any(c.fingerprint), '\\0', " +
                    "any(c.access), '\\0', toString(any(c.format)), '\\0', toString(any(c.table_uuid)))))), '') AS sole",
            )
        changesSql.substringAfter("(SELECT ").substringBefore(" FROM ").assert().contains("table_uuid")

        val freshnessSql = ClickHouseCatalogProtocol.catalogFreshnessSql("analytics")
        freshnessSql.assert()
            .contains("FROM `analytics`.wow_catalog")
            .contains("WHERE `database` = {database:String} AND writer = currentUser()")
            .contains("AND `table` IN {names:Array(String)}")
            .contains("toInt64(toUnixTimestamp64Milli(now64(3)) - toUnixTimestamp64Milli(written_at)) AS age_ms")
            .contains("ORDER BY written_at DESC")
            .contains("LIMIT 1 BY `table`, fingerprint, table_uuid, format")
            .doesNotContain(" FINAL ")
    }

    @Test
    fun `verifyTrustworthy accepts ReplacingMergeTree engines with MATERIALIZED currentUser writer`() {
        for (engine in listOf("ReplacingMergeTree", "ReplicatedReplacingMergeTree", "SharedReplacingMergeTree")) {
            ClickHouseCatalogProtocol.verifyTrustworthy(
                database = "analytics",
                engine = engine,
                hasWriterColumn = true,
                writerKind = "MATERIALIZED",
                writerExpression = "currentUser()",
            )
        }
    }

    @Test
    fun `verifyTrustworthy refuses non-replacing engines and untrusted writer columns`() {
        assertThrows<IllegalStateException> {
            ClickHouseCatalogProtocol.verifyTrustworthy("analytics", "MergeTree", true, "MATERIALIZED", "currentUser()")
        }.message.assert().contains("on MergeTree")

        assertThrows<IllegalStateException> {
            ClickHouseCatalogProtocol.verifyTrustworthy(
                "analytics",
                "ReplicatedSharedReplacingMergeTree",
                true,
                "MATERIALIZED",
                "currentUser()",
            )
        }.message.assert().contains("on ReplicatedSharedReplacingMergeTree")

        assertThrows<IllegalStateException> {
            ClickHouseCatalogProtocol.verifyTrustworthy("analytics", "ReplacingMergeTree", false, "", "")
        }.message.assert().contains("no `writer` column")

        assertThrows<IllegalStateException> {
            ClickHouseCatalogProtocol.verifyTrustworthy("analytics", "ReplacingMergeTree", true, "", "")
        }.message.assert().contains("a plain `writer` column")

        assertThrows<IllegalStateException> {
            ClickHouseCatalogProtocol.verifyTrustworthy("analytics", "ReplacingMergeTree", true, "DEFAULT", "'svc'")
        }.message.assert().contains("`writer` DEFAULT 'svc'")
    }

    @Test
    fun `probe and grant SQL queries reference wow_catalog and system tables`() {
        ClickHouseCatalogProtocol.EXISTS_PROBE_SQL.assert().contains("system.tables").contains("wow_catalog")
        ClickHouseCatalogProtocol.ENGINE_PROBE_SQL.assert().contains("system.tables").contains("wow_catalog")
        ClickHouseCatalogProtocol.COLUMNS_PROBE_SQL.assert().contains("system.columns").contains("wow_catalog")
        ClickHouseCatalogProtocol.INSERT_GRANTS_SQL.assert().contains("system.grants").contains("INSERT")
        ClickHouseCatalogProtocol.ROLE_GRANTS_SQL.assert().contains("system.role_grants")
        ClickHouseCatalogProtocol.CATALOG_DATABASES_SQL.assert().contains("system.tables").contains("wow_catalog")
    }
}
