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
import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouseException
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * Verifies [ClickHouseDatasetWarehouse] profile-hardening and [ClickHouseWarehouseCatalog] empty-database `Distributed`
 * handling against a real ClickHouse server.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseDatasetWarehouseProfileIntegrationTest {
    private val container = WowContainers.clickHouse
    private val admin: Client = clientWith()

    init {
        execute("DROP DATABASE IF EXISTS $VIEWS_DB")
        execute("DROP DATABASE IF EXISTS $SHOP_DB")
        execute("CREATE DATABASE $SHOP_DB")
        execute("DROP TABLE IF EXISTS default.$EMPTY_DB_LOCAL")
        execute(
            "CREATE TABLE default.$EMPTY_DB_LOCAL (id String, version UInt32) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY id",
        )
        execute("CREATE TABLE $SHOP_DB.$EMPTY_DB_LOCAL (id String, version UInt32) ENGINE = MergeTree ORDER BY id")
        execute(
            "CREATE TABLE $SHOP_DB.$EMPTY_DB_DIST AS default.$EMPTY_DB_LOCAL " +
                "ENGINE = Distributed('default', '', '$EMPTY_DB_LOCAL', sipHash64(id))",
        )
    }

    @AfterAll
    fun close() {
        runCatching { execute("DROP TABLE IF EXISTS default.$EMPTY_DB_LOCAL") }
        runCatching { execute("DROP DATABASE IF EXISTS $SHOP_DB") }
        runCatching { execute("DROP DATABASE IF EXISTS $VIEWS_DB") }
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

    private fun artifact(view: String, select: String): DatasetArtifact = DatasetArtifact(
        context = "shop",
        name = view,
        version = 1,
        database = VIEWS_DB,
        view = view,
        ddl = "CREATE OR REPLACE VIEW `$VIEWS_DB`.`$view` AS $select",
        scope = DatasetScope(tenantless = true),
        fields = emptyList(),
        sources = listOf("src-1"),
        sourceColumns = emptyList(),
    )

    @Test
    fun `limit profile never truncates ClickHouseDatasetWarehouse columns or hides unservable columns`(): Unit =
        runBlocking {
            clientWith("limit" to "1").use { limited ->
                val warehouse = ClickHouseDatasetWarehouse(limited)
                val columns = warehouse.create(
                    artifact("v_valid", "SELECT 'a' AS id, toInt64(1) AS qty, true AS active"),
                )
                columns.map { it.name }.assert().containsExactly("id", "qty", "active")

                // Unservable column at position 2 must still be detected and refused even under limit=1.
                assertThrows<DatasetWarehouseException> {
                    runBlocking {
                        warehouse.create(artifact("v_bad", "SELECT 'a' AS id, [toInt64(1)] AS nums"))
                    }
                }.message.assert().contains("nums Array(Int64)")

                val described = checkNotNull(
                    warehouse.describe("SELECT 'a' AS id, toInt64(1) AS qty, true AS active"),
                )
                described.map { it.name }.assert().containsExactly("id", "qty", "active")
            }
        }

    @Test
    fun `break overflow mode fails closed with code 396 in ClickHouseDatasetWarehouse instead of truncating columns`(): Unit =
        runBlocking {
            clientWith(
                "max_rows_to_sort" to "1",
                "sort_overflow_mode" to "break",
            ).use { truncating ->
                val warehouse = ClickHouseDatasetWarehouse(truncating)
                val error = assertThrows<DatasetWarehouseException> {
                    runBlocking {
                        warehouse.create(
                            artifact("v_overflow", "SELECT 'a' AS id, toInt64(1) AS qty, true AS active"),
                        )
                    }
                }
                val serverCode = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<ServerException>()
                    .firstOrNull()?.code
                serverCode.assert().isEqualTo(TOO_MANY_ROWS_CODE)
            }
        }

    @Test
    fun `empty-database Distributed table outside default is UNSUPPORTED for read mode while still linked in sameRows`(): Unit =
        runBlocking {
            val catalog = ClickHouseWarehouseCatalog(admin, "warehouse", listOf(SHOP_DB))
            // Read-mode verdict must fail closed rather than assume SHOP_DB.EMPTY_DB_LOCAL (MergeTree -> DIRECT).
            val table = checkNotNull(catalog.table(SHOP_DB, EMPTY_DB_DIST))
            table.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
            table.readProblem.assert().isNotNull()

            // Access-policy spread linking conservatively keeps linking the same-database namesake.
            catalog.sameRows(SHOP_DB, EMPTY_DB_LOCAL).assert()
                .contains(WarehouseTableName(SHOP_DB, EMPTY_DB_DIST))
            catalog.sameRows(SHOP_DB, EMPTY_DB_DIST).assert()
                .contains(WarehouseTableName(SHOP_DB, EMPTY_DB_LOCAL))
        }

    @OptIn(InternalWowApi::class, WowSpi::class)
    @Test
    fun `locked http_write_exception_in_output_format 0 passes catalog and warehouse reads while 1 fails with code 452`(): Unit =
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
                    exec("CREATE DATABASE lock_shop")
                    exec("CREATE TABLE lock_shop.orders (id String) ENGINE = MergeTree ORDER BY id")
                    exec("CREATE SETTINGS PROFILE lock_cat_0 SETTINGS http_write_exception_in_output_format = 0 CONST")
                    exec("CREATE SETTINGS PROFILE lock_cat_1 SETTINGS http_write_exception_in_output_format = 1 CONST")
                    exec("CREATE USER cat_lock0 IDENTIFIED BY 'pw0' SETTINGS PROFILE 'lock_cat_0'")
                    exec("CREATE USER cat_lock1 IDENTIFIED BY 'pw1' SETTINGS PROFILE 'lock_cat_1'")
                    exec(
                        "GRANT SELECT, INSERT, CREATE TABLE, CREATE DATABASE, CREATE VIEW, DROP VIEW, DROP TABLE ON *.* " +
                            "TO cat_lock0, cat_lock1",
                    )

                    connect("cat_lock0", "pw0").use { c0 ->
                        val catalog = ClickHouseWarehouseCatalog(c0, "warehouse", listOf("lock_shop"))
                        catalog.watchSnapshot().getValue("lock_shop").also { it.failure.assert().isNull() }
                            .tables.map { it.name }.assert().containsExactly("orders")
                        val warehouse = ClickHouseDatasetWarehouse(c0)
                        val cols = warehouse.create(artifact("v_lock0", "SELECT 'a' AS id"))
                        cols.map { it.name }.assert().containsExactly("id")
                        checkNotNull(warehouse.describe("SELECT 'a' AS id")).map { it.name }.assert()
                            .containsExactly("id")
                    }
                    connect("cat_lock1", "pw1").use { c1 ->
                        val catalog = ClickHouseWarehouseCatalog(c1, "warehouse", listOf("lock_shop"))
                        val catalogErr = checkNotNull(catalog.watchSnapshot().getValue("lock_shop").failure)
                        ClickHouseFailures.codeOf(catalogErr).assert().isEqualTo(SETTING_CONSTRAINT_VIOLATION_CODE)
                        val warehouse = ClickHouseDatasetWarehouse(c1)
                        val createErr = assertThrows<StorageUnavailableException> {
                            runBlocking { warehouse.create(artifact("v_lock1", "SELECT 'a' AS id")) }
                        }
                        ClickHouseFailures.codeOf(createErr).assert().isEqualTo(SETTING_CONSTRAINT_VIOLATION_CODE)
                        val describeErr = assertThrows<StorageUnavailableException> {
                            runBlocking { warehouse.describe("SELECT 'a' AS id") }
                        }
                        ClickHouseFailures.codeOf(describeErr).assert().isEqualTo(SETTING_CONSTRAINT_VIOLATION_CODE)
                    }
                }
            }
        }

    private companion object {
        const val TOO_MANY_ROWS_CODE = 396
        const val SETTING_CONSTRAINT_VIOLATION_CODE = 452
        const val VIEWS_DB = "wow_ds_warehouse_profile_it"
        const val SHOP_DB = "wow_ds_warehouse_shop_it"
        const val EMPTY_DB_LOCAL = "wow_cat_empty_db_orders_local"
        const val EMPTY_DB_DIST = "wow_cat_empty_db_orders_dist"
    }
}
