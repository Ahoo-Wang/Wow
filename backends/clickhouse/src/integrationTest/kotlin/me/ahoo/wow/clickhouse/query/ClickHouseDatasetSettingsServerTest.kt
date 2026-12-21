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
package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The listed resource settings of a dataset's statements on a real server ([ClickHouseDatasetOptions.settings]). */
class ClickHouseDatasetSettingsServerTest {
    private val client = ClickHouseContainers.client

    @Test
    fun `every setting accepted is a setting of the server`(): Unit = runBlocking {
        ClickHouseExecutor(client).all(ClickHouseStatement("SELECT name FROM system.settings"))
            .map { it.get("name").stringValue() }
            .assert().containsAll(ClickHouseDatasetOptions.RESOURCE_SETTINGS).containsAll(FinalReads.SETTINGS.keys)
    }

    /** A mode a newer server brings stops this test: one the minimum version knows too belongs in [FinalReads]. */
    @Test
    fun `a read with FINAL sends every overflow mode the server knows`(): Unit = runBlocking {
        val modes = ClickHouseExecutor(client)
            .all(ClickHouseStatement("SELECT name FROM system.settings WHERE name LIKE '%overflow_mode%'"))
            .map { it.get("name").stringValue() }
        FinalReads.SETTINGS.filterValues { it == ClickHouseDatasetOptions.THROW }.keys.assert().containsAll(modes)
    }

    /** The application's client asks for one faster form or the cache: a row replaced in another part is answered by none. */
    @Test
    fun `a read with FINAL answers no replaced row whatever its client asks for`(): Unit = runBlocking {
        val table = "${ClickHouseContainers.DATABASE}.final_reads"
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $table")
        ClickHouseContainers.execute(
            "CREATE TABLE $table (id String, month UInt8, status String, version UInt32, " +
                "INDEX status_set status TYPE set(0) GRANULARITY 1) " +
                "ENGINE = ReplacingMergeTree(version) PARTITION BY month ORDER BY id",
        )
        ClickHouseContainers.execute("SYSTEM STOP MERGES $table")
        // Each replaced in another part: the first in its own partition, the second in the next.
        ClickHouseContainers.execute("INSERT INTO $table VALUES ('same', 1, 'open', 1)")
        ClickHouseContainers.execute("INSERT INTO $table VALUES ('same', 1, 'closed', 2)")
        ClickHouseContainers.execute("INSERT INTO $table VALUES ('moved', 1, 'open', 1)")
        ClickHouseContainers.execute("INSERT INTO $table VALUES ('moved', 2, 'closed', 2)")
        val open = ClickHouseStatement("SELECT id FROM $table FINAL WHERE status = 'open' ORDER BY id")
        mapOf(
            "use_skip_indexes_if_final" to listOf("moved", "same"),
            "do_not_merge_across_partitions_select_final" to listOf("moved"),
        ).forEach { (setting, replaced) ->
            clientAsking(setting to "1").use { faster ->
                faster.queryAll(open.sql).map { it.getString("id") }.assert().describedAs(setting).isEqualTo(replaced)
                ClickHouseExecutor(faster).all(open).assert().describedAs(setting).isEmpty()
            }
        }

        val ids = ClickHouseStatement("SELECT id FROM $table FINAL ORDER BY id")
        listOf("limit", "offset").forEach { setting ->
            clientAsking(setting to "1").use { cutting ->
                cutting.queryAll(ids.sql).assert().describedAs(setting).hasSize(1)
                ClickHouseExecutor(cutting).all(ids).assert().describedAs(setting).hasSize(2)
            }
        }

        val same = ClickHouseStatement("SELECT status FROM $table FINAL WHERE id = 'same'")
        clientAsking("use_query_cache" to "1").use { cached ->
            cached.queryAll(same.sql).single().getString("status").assert().isEqualTo("closed")
            ClickHouseContainers.execute("INSERT INTO $table VALUES ('same', 1, 'paid', 3)")
            cached.queryAll(same.sql).single().getString("status").assert().isEqualTo("closed")
            ClickHouseExecutor(cached).all(same).single().get("status").stringValue().assert().isEqualTo("paid")
        }
    }

    private fun clientAsking(vararg settings: Pair<String, String>): Client {
        val container = WowContainers.clickHouse
        return Client.Builder().addEndpoint(container.httpUrl).setUsername(container.username)
            .setPassword(container.password)
            .apply { settings.forEach { (name, value) -> serverSetting(name, value) } }.build()
    }

    /** The application's client asks for part of the groups of a query over a limit: the statement's own mode wins. */
    @Test
    fun `a query over a limit fails whatever overflow mode it would run under`(): Unit = runBlocking {
        val container = WowContainers.clickHouse
        val groups = "SELECT number AS bucket FROM numbers(1000000) GROUP BY bucket"
        Client.Builder().addEndpoint(container.httpUrl).setUsername(container.username).setPassword(container.password)
            .serverSetting("group_by_overflow_mode", "any")
            .build().use { partial ->
                partial.queryAll("SELECT count() AS groups FROM ($groups) SETTINGS max_rows_to_group_by = 10")
                    .single().getLong("groups").assert().isLessThan(1_000_000)
                val executor = ClickHouseExecutor(partial, mapOf("max_rows_to_group_by" to "10"))
                val error = assertThrows<Exception> { executor.all(ClickHouseStatement(groups)) }
                generateSequence<Throwable>(error) { it.cause }.any { "TOO_MANY_ROWS" in it.message.orEmpty() }
                    .assert().describedAs(error.toString()).isTrue()
            }
    }
}
