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

import com.clickhouse.client.api.Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * Verifies [ClickHouseMetadata.READ_SETTINGS] and fail-closed empty-database `Distributed` resolution against a real
 * ClickHouse server: truncating profile settings never silently drop metadata rows in [ClientStatements] or
 * [ClickHouseExecutor], and an empty `Distributed` database outside `default` never misclassifies a same-named table.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseMetadataProfileIntegrationTest {
    private val container = WowContainers.clickHouse
    private val admin: Client = clientWith()

    init {
        execute("DROP DATABASE IF EXISTS $DATABASE")
        execute("DROP DATABASE IF EXISTS $OTHER_DB")
        execute("CREATE DATABASE $DATABASE")
        execute("CREATE DATABASE $OTHER_DB")
        execute("CREATE TABLE $DATABASE.three_cols (a String, b Int64, c Bool) ENGINE = MergeTree ORDER BY a")
        execute(
            "CREATE TABLE $OTHER_DB.remote_local (id String, version UInt32) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY id",
        )
        execute(
            "CREATE TABLE $DATABASE.remote_dist AS $OTHER_DB.remote_local " +
                "ENGINE = Distributed('default', '$OTHER_DB', 'remote_local', sipHash64(id))",
        )
        // Empty-database Distributed table outside `default` with a plain MergeTree namesake in its own database and a
        // ReplacingMergeTree in `default`: verdicts must fail closed rather than inspect DATABASE.orders_local.
        execute("DROP TABLE IF EXISTS default.$EMPTY_DB_LOCAL")
        execute(
            "CREATE TABLE default.$EMPTY_DB_LOCAL (id String, version UInt32) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY id",
        )
        execute("CREATE TABLE $DATABASE.$EMPTY_DB_LOCAL (id String, version UInt32) ENGINE = MergeTree ORDER BY id")
        execute(
            "CREATE TABLE $DATABASE.$EMPTY_DB_DIST AS default.$EMPTY_DB_LOCAL " +
                "ENGINE = Distributed('default', '', '$EMPTY_DB_LOCAL', sipHash64(id))",
        )
    }

    @AfterAll
    fun close() {
        runCatching { execute("DROP TABLE IF EXISTS default.$EMPTY_DB_LOCAL") }
        runCatching { execute("DROP DATABASE IF EXISTS $DATABASE") }
        runCatching { execute("DROP DATABASE IF EXISTS $OTHER_DB") }
        admin.close()
    }

    private fun execute(sql: String) {
        admin.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun clientWith(vararg settings: Pair<String, String>): Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .apply { settings.forEach { (name, value) -> serverSetting(name, value) } }
        .build()

    @Test
    fun `truncating limit, offset, or result filter settings never cut ClientStatements or ClickHouseExecutor metadata reads`(): Unit =
        runBlocking {
            listOf(
                "limit" to "1",
                "offset" to "1",
                "additional_result_filter" to "name = 'a'",
            ).forEach { (setting, value) ->
                clientWith(setting to value).use { limited ->
                    // Control: an unhardened queryAll is truncated by the profile setting.
                    val bare = limited.queryAll(
                        ClickHouseMetadata.COLUMNS_SQL,
                        ClickHouseMetadata.tableParams(DATABASE, "three_cols"),
                    )
                    bare.size.assert().describedAs("control bare queryAll under $setting=$value").isLessThan(3)

                    // Hardened ClientStatements and ClickHouseExecutor return all three columns and cross-db locals.
                    val statements = ClientStatements(limited)
                    statements.columns(DATABASE, "three_cols").map { it.name }.assert()
                        .describedAs("ClientStatements.columns under $setting=$value")
                        .containsExactly("a", "b", "c")
                    val snapshot = statements.snapshot(DATABASE, listOf("three_cols", "remote_dist"))
                    snapshot.columns("three_cols").map { it.name }.assert()
                        .describedAs("ClientStatements.snapshot columns under $setting=$value")
                        .containsExactly("a", "b", "c")
                    checkNotNull(snapshot.engine("remote_dist")).engine.assert()
                        .describedAs("ClientStatements.snapshot cross-db Distributed under $setting=$value")
                        .isEqualTo("ReplacingMergeTree")
                    ClickHouseExecutor(limited).table(DATABASE, "three_cols").columns.keys.assert()
                        .describedAs("ClickHouseExecutor.table under $setting=$value")
                        .containsExactly("a", "b", "c")
                }
            }
            // Control + check for serverVersion() under additional_result_filter.
            clientWith("additional_result_filter" to "version = ''").use { filtered ->
                filtered.queryAll(ClickHouseServerVersion.VERSION_QUERY).assert().isEmpty()
                ClickHouseExecutor(filtered).serverVersion().assert().isNotBlank()
                ClientStatements(filtered).serverVersion().assert().isNotBlank()
            }
        }

    @Test
    fun `break overflow mode fails closed with code 396 instead of silently truncating metadata reads`(): Unit =
        runBlocking {
            clientWith(
                "max_rows_to_sort" to "1",
                "sort_overflow_mode" to "break",
            ).use { truncating ->
                // Control: an unhardened queryAll succeeds under break overflow instead of throwing.
                truncating.queryAll(
                    ClickHouseMetadata.COLUMNS_SQL,
                    ClickHouseMetadata.tableParams(DATABASE, "three_cols"),
                ).assert().describedAs("control bare queryAll under break overflow").isNotEmpty()

                val statements = ClientStatements(truncating)
                val columnsErr = assertThrows<Exception> {
                    runBlocking { statements.columns(DATABASE, "three_cols") }
                }
                ClickHouseFailures.codeOf(columnsErr).assert().isEqualTo(TOO_MANY_ROWS_CODE)

                val snapshotErr = assertThrows<Exception> {
                    runBlocking { statements.snapshot(DATABASE, listOf("three_cols", "remote_dist")) }
                }
                ClickHouseFailures.codeOf(snapshotErr).assert().isEqualTo(TOO_MANY_ROWS_CODE)

                val executorErr = assertThrows<Exception> {
                    runBlocking { ClickHouseExecutor(truncating).table(DATABASE, "three_cols") }
                }
                ClickHouseFailures.codeOf(executorErr).assert().isEqualTo(TOO_MANY_ROWS_CODE)
            }
        }

    @Test
    fun `empty-database Distributed table outside default fails closed instead of inspecting same-named local table`(): Unit =
        runBlocking {
            val statements = ClientStatements(admin)
            val engine = checkNotNull(statements.engine(DATABASE, EMPTY_DB_DIST))
            engine.engine.assert().isEqualTo("Distributed")
            engine.table.assert().isNull()

            val snapEngine = checkNotNull(statements.snapshot(DATABASE, listOf(EMPTY_DB_DIST)).engine(EMPTY_DB_DIST))
            snapEngine.assert().isEqualTo(engine)

            // Must be Unsupported rather than Direct (which inspecting DATABASE.EMPTY_DB_LOCAL MergeTree would yield).
            val table = ClickHouseExecutor(admin).table(DATABASE, EMPTY_DB_DIST)
            table.supportsFinal.assert().isFalse()
            table.finalVerdict.assert().isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
        }

    @Test
    fun `locked http_write_exception_in_output_format 0 passes while 1 keeps Sink binary metadata working and refuses JSON reads with 452`(): Unit =
        runBlocking {
            WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").use { isolated ->
                isolated.start()
                fun connect(user: String, password: String): Client = Client.Builder()
                    .addEndpoint(isolated.httpUrl)
                    .setUsername(user)
                    .setPassword(password)
                    .build()
                connect(isolated.username, isolated.password).use { root ->
                    fun exec(sql: String) = root.execute(sql).get(1, TimeUnit.MINUTES).close()
                    exec("CREATE DATABASE lock_db")
                    val stateCols = ClickHouseSinkSchema.STATE_COLUMNS.joinToString(", ") {
                        "${ClickHouseSql.identifier(it.name)} ${it.type}"
                    }
                    exec(
                        "CREATE TABLE lock_db.shop__order__state ($stateCols) " +
                            "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
                    )
                    exec("CREATE SETTINGS PROFILE lock_exc_0 SETTINGS http_write_exception_in_output_format = 0 CONST")
                    exec("CREATE SETTINGS PROFILE lock_exc_1 SETTINGS http_write_exception_in_output_format = 1 CONST")
                    exec("CREATE USER u_lock0 IDENTIFIED BY 'pw0' SETTINGS PROFILE 'lock_exc_0'")
                    exec("CREATE USER u_lock1 IDENTIFIED BY 'pw1' SETTINGS PROFILE 'lock_exc_1'")
                    exec("GRANT SELECT ON *.* TO u_lock0, u_lock1")

                    val ref = AggregateType("shop", "order").ref("t1", "o1")
                    connect("u_lock0", "pw0").use { c0 ->
                        val statements = ClientStatements(c0)
                        statements.columns("lock_db", "shop__order__state").assert().isNotEmpty()
                        statements.stateRows("lock_db", "shop__order__state", listOf(ref)).assert().isEmpty()
                        ClickHouseExecutor(c0).table("lock_db", "shop__order__state").columns.assert().isNotEmpty()
                    }
                    connect("u_lock1", "pw1").use { c1 ->
                        val statements = ClientStatements(c1)
                        // Binary Sink metadata reads do not send http_write_exception_in_output_format.
                        statements.columns("lock_db", "shop__order__state").assert().isNotEmpty()
                        statements.snapshot("lock_db", listOf("shop__order__state"))
                            .columns("shop__order__state").assert().isNotEmpty()
                        val stateErr = assertThrows<Exception> {
                            runBlocking { statements.stateRows("lock_db", "shop__order__state", listOf(ref)) }
                        }
                        ClickHouseFailures.codeOf(stateErr).assert().isEqualTo(SETTING_CONSTRAINT_VIOLATION_CODE)
                        val execErr = assertThrows<Exception> {
                            runBlocking { ClickHouseExecutor(c1).table("lock_db", "shop__order__state") }
                        }
                        ClickHouseFailures.codeOf(execErr).assert().isEqualTo(SETTING_CONSTRAINT_VIOLATION_CODE)
                    }
                }
            }
        }

    private companion object {
        const val TOO_MANY_ROWS_CODE = 396
        const val SETTING_CONSTRAINT_VIOLATION_CODE = 452
        const val DATABASE = "wow_meta_profile_it"
        const val OTHER_DB = "wow_meta_profile_other_it"
        const val EMPTY_DB_LOCAL = "wow_empty_db_orders_local"
        const val EMPTY_DB_DIST = "wow_empty_db_orders_dist"
    }
}
