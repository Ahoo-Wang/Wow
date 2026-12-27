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
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Verifies grant-hidden vs absent table behavior against a real ClickHouse server with access management enabled:
 * - `wow_catalog` without `SELECT` grant is refused rather than treated as absent;
 * - `GRANT SELECT ON <db>.wow_catalog` on a database before `wow_catalog` exists returns absent, then reads once created;
 * - `SQL SECURITY DEFINER` `_state_flat` views handle hidden `_state`, `GRANT SHOW TABLES`-only verification, and
 *   dropped backing `_state`.
 */
@OptIn(InternalWowApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseCatalogVisibilityIntegrationTest {
    private val container =
        WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").also { it.start() }
    private val admin = clientOf(container.username, container.password)

    private fun clientOf(user: String, password: String): Client =
        Client.Builder().addEndpoint(container.httpUrl).setUsername(user).setPassword(password).build()

    private fun execute(vararg statements: String) =
        statements.forEach { admin.execute(it).get(1, TimeUnit.MINUTES).close() }

    @AfterAll
    fun close() {
        admin.close()
        container.stop()
    }

    @Test
    fun `wow_catalog without SELECT grant is refused while granted absent table becomes readable once created`(): Unit =
        runBlocking {
            execute(
                "CREATE DATABASE vis_hidden",
                "CREATE DATABASE vis_future",
                "CREATE TABLE vis_hidden.orders (id String) ENGINE = MergeTree ORDER BY id",
                "CREATE TABLE vis_future.orders (id String) ENGINE = MergeTree ORDER BY id",
                "CREATE USER cat_reader IDENTIFIED BY 'pw'",
                "GRANT SELECT ON vis_hidden.orders TO cat_reader",
                "GRANT SELECT ON vis_future.orders TO cat_reader",
                "GRANT SELECT ON vis_future.wow_catalog TO cat_reader",
                "GRANT SELECT ON system.grants TO cat_reader",
                "GRANT SELECT ON system.role_grants TO cat_reader",
            )
            clientOf("cat_reader", "pw").use { reader ->
                val catalog = ClickHouseWarehouseCatalog(
                    reader,
                    "ch",
                    listOf("vis_hidden", "vis_future"),
                    metadataTtl = Duration.ZERO,
                )

                // vis_hidden lacks GRANT SELECT on wow_catalog -> refused across all catalog paths.
                assertThrows<ClickHouseCatalogHiddenException> {
                    runBlocking { catalog.catalogRows("vis_hidden", "orders") }
                }.message.assert().contains("vis_hidden.wow_catalog", "SELECT")

                // vis_future has GRANT SELECT on wow_catalog even though the table does not exist yet -> Absent.
                catalog.catalogRows("vis_future", "orders").assert().isEmpty()

                val snapshots = catalog.watchSnapshot()
                val hiddenFailure = checkNotNull(snapshots.getValue("vis_hidden").failure)
                hiddenFailure.assert().isInstanceOf(ClickHouseCatalogHiddenException::class.java)
                hiddenFailure.message.assert().contains("vis_hidden.wow_catalog", "SELECT")
                snapshots.getValue("vis_future").failure.assert().isNull()
                snapshots.getValue("vis_future").changes.assert().isEmpty()
                snapshots.getValue("vis_future").tables.map { it.name }.assert().containsExactly("orders")

                // CatalogInserterWatcher flags vis_hidden.wow_catalog rather than skipping it silently.
                val inserters = CatalogInserterWatcher(
                    reader,
                    listOf("vis_hidden", "vis_future"),
                    setOf("sink"),
                    testCatalogServerLaunch,
                )
                inserters.look().single().assert().contains("vis_hidden.wow_catalog", "SELECT")
                inserters.healthSnapshot().hiddenCatalogDatabases.assert().containsExactly("vis_hidden")

                // Create vis_future.wow_catalog and insert one row -> reader sees it without any new grant.
                val uuid = checkNotNull(catalog.table("vis_future", "orders")).uuid
                execute(
                    ClickHouseCatalog.ddl("vis_future"),
                    "INSERT INTO vis_future.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access) " +
                        "VALUES (1, 'vis_future', 'orders', '$uuid', 'fp-1', 'default')",
                )
                catalog.catalogRows("vis_future", "orders").single().table.assert().isEqualTo("orders")
                catalog.watchSnapshot().getValue("vis_future").also { it.failure.assert().isNull() }
                    .changes.assert().containsKey("orders")
            }
        }

    @Test
    fun `DEFINER _state_flat handles hidden _state, SHOW TABLES verification without SELECT, and dropped _state`(): Unit =
        runBlocking {
            val fmt = ClickHouseSinkSchema.FORMAT_COMMENT
            execute(
                "CREATE DATABASE vis_flat",
                "CREATE TABLE vis_flat.shop__good__state (tenant_id String, aggregate_id String, version UInt32) " +
                    "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id) COMMENT '$fmt'",
                "CREATE TABLE vis_flat.shop__bad__state (tenant_id String, aggregate_id String, version UInt32) " +
                    "ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id) COMMENT '$fmt'",
                "CREATE VIEW vis_flat.shop__good__state_flat DEFINER = `${container.username}` SQL SECURITY DEFINER AS " +
                    "(SELECT tenant_id, aggregate_id, version FROM vis_flat.shop__good__state FINAL) COMMENT '$fmt'",
                "CREATE VIEW vis_flat.shop__bad__state_flat DEFINER = `${container.username}` SQL SECURITY DEFINER AS " +
                    "(SELECT tenant_id, aggregate_id, version FROM vis_flat.shop__bad__state) COMMENT '$fmt'",
                "CREATE USER flat_reader IDENTIFIED BY 'pw'",
                "GRANT SELECT ON vis_flat.shop__good__state_flat TO flat_reader",
                "GRANT SELECT ON vis_flat.shop__bad__state_flat TO flat_reader",
            )
            clientOf("flat_reader", "pw").use { reader ->
                val catalog = ClickHouseWarehouseCatalog(reader, "ch", listOf("vis_flat"), metadataTtl = Duration.ZERO)

                // 1. Backing _state hidden -> Sink-made _state_flat returns DIRECT with hiddenBackingState set
                //    (relying on Sink DDL check for trusted Wow sources while analyst sources still refuse it).
                listOf("shop__good__state", "shop__bad__state").forEach { backing ->
                    val hidden = checkNotNull(catalog.table("vis_flat", "${backing}_flat"))
                    hidden.readMode.assert().isEqualTo(TableReadMode.DIRECT)
                    hidden.hiddenBackingState.assert().isEqualTo("vis_flat.$backing")
                }

                // 2. GRANT SHOW TABLES (no SELECT!) lets catalog inspect backing _state without data access.
                execute(
                    "GRANT SHOW TABLES ON vis_flat.shop__good__state TO flat_reader",
                    "GRANT SHOW TABLES ON vis_flat.shop__bad__state TO flat_reader",
                )
                // Control: data read on _state is still denied with 497.
                val selectErr = assertThrows<Exception> {
                    reader.queryAll("SELECT * FROM vis_flat.shop__good__state")
                }
                ClickHouseFailures.codeOf(selectErr).assert().isEqualTo(ClickHouseFailures.ACCESS_DENIED_CODE)

                // Catalog now verifies engines: ReplacingMergeTree -> DIRECT, plain MergeTree -> UNSUPPORTED.
                checkNotNull(catalog.table("vis_flat", "shop__good__state_flat")).readMode.assert()
                    .isEqualTo(TableReadMode.DIRECT)
                val badVerified = checkNotNull(catalog.table("vis_flat", "shop__bad__state_flat"))
                badVerified.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                badVerified.readProblem.assert().contains("shop__bad__state", "MergeTree")

                // 3. Drop backing _state while SHOW TABLES grant holds -> EXISTS returns 0 -> UNSUPPORTED "does not exist".
                execute("DROP TABLE vis_flat.shop__good__state SYNC")
                val dropped = checkNotNull(catalog.table("vis_flat", "shop__good__state_flat"))
                dropped.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                dropped.readProblem.assert().contains("shop__good__state", "does not exist")
            }
        }

    private fun setupDistributedVisibilityDb() {
        val fmt = ClickHouseSinkSchema.FORMAT_COMMENT
        execute(
            "CREATE DATABASE vis_dist",
            "CREATE TABLE vis_dist.shop__ok__state_local (tenant_id String, aggregate_id String, version UInt32) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id) COMMENT '$fmt'",
            "CREATE TABLE vis_dist.shop__ok__state AS vis_dist.shop__ok__state_local " +
                "ENGINE = Distributed('default', 'vis_dist', 'shop__ok__state_local', sipHash64(tenant_id, aggregate_id)) " +
                "COMMENT '$fmt'",
            "CREATE VIEW vis_dist.shop__ok__state_flat DEFINER = `${container.username}` SQL SECURITY DEFINER AS " +
                "(SELECT tenant_id, aggregate_id, version FROM vis_dist.shop__ok__state FINAL) COMMENT '$fmt'",
            "CREATE TABLE vis_dist.shop__rand__state_local (tenant_id String, aggregate_id String, version UInt32) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id) COMMENT '$fmt'",
            "CREATE TABLE vis_dist.shop__rand__state AS vis_dist.shop__rand__state_local " +
                "ENGINE = Distributed('default', 'vis_dist', 'shop__rand__state_local', rand()) COMMENT '$fmt'",
            "CREATE VIEW vis_dist.shop__rand__state_flat DEFINER = `${container.username}` SQL SECURITY DEFINER AS " +
                "(SELECT tenant_id, aggregate_id, version FROM vis_dist.shop__rand__state FINAL) COMMENT '$fmt'",
            "CREATE TABLE vis_dist.shop__plain__state_local (tenant_id String, aggregate_id String, version UInt32) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id) COMMENT '$fmt'",
            "CREATE TABLE vis_dist.shop__plain__state AS vis_dist.shop__plain__state_local " +
                "ENGINE = Distributed('default', 'vis_dist', 'shop__plain__state_local', sipHash64(tenant_id, aggregate_id)) " +
                "COMMENT '$fmt'",
            "CREATE VIEW vis_dist.shop__plain__state_flat DEFINER = `${container.username}` SQL SECURITY DEFINER AS " +
                "(SELECT tenant_id, aggregate_id, version FROM vis_dist.shop__plain__state) COMMENT '$fmt'",
            ClickHouseCatalog.ddl("vis_dist"),
            "CREATE USER dist_reader IDENTIFIED BY 'pw'",
            "GRANT SELECT ON vis_dist.shop__ok__state_flat TO dist_reader",
            "GRANT SELECT ON vis_dist.shop__rand__state_flat TO dist_reader",
            "GRANT SELECT ON vis_dist.shop__plain__state_flat TO dist_reader",
            "GRANT SHOW TABLES ON vis_dist.shop__ok__state TO dist_reader",
            "GRANT SHOW TABLES ON vis_dist.shop__rand__state TO dist_reader",
            "GRANT SHOW TABLES ON vis_dist.shop__plain__state TO dist_reader",
            "GRANT SHOW TABLES ON vis_dist.wow_catalog TO dist_reader",
        )
    }

    @Test
    fun `DEFINER _state_flat over Distributed _state handles hidden _state_local and SHOW TABLES-only wow_catalog`(): Unit =
        runBlocking {
            setupDistributedVisibilityDb()
            clientOf("dist_reader", "pw").use { reader ->
                val catalog = ClickHouseWarehouseCatalog(reader, "ch", listOf("vis_dist"), metadataTtl = Duration.ZERO)

                // 1. Distributed _state visible via SHOW TABLES while _state_local is hidden -> UNSUPPORTED naming SHOW TABLES.
                val hiddenOk = checkNotNull(catalog.table("vis_dist", "shop__ok__state_flat"))
                hiddenOk.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                hiddenOk.readProblem.assert()
                    .contains("vis_dist.shop__ok__state_local", "not visible", "SHOW TABLES")
                    .doesNotContain("does not exist")
                val hiddenRand = checkNotNull(catalog.table("vis_dist", "shop__rand__state_flat"))
                hiddenRand.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                hiddenRand.readProblem.assert().contains("vis_dist.shop__rand__state_local", "not visible")

                // 2. Grant SHOW TABLES on _state_local (no SELECT!) -> catalog verifies local engines and sharding keys.
                execute(
                    "GRANT SHOW TABLES ON vis_dist.shop__ok__state_local TO dist_reader",
                    "GRANT SHOW TABLES ON vis_dist.shop__rand__state_local TO dist_reader",
                    "GRANT SHOW TABLES ON vis_dist.shop__plain__state_local TO dist_reader",
                )
                checkNotNull(catalog.table("vis_dist", "shop__ok__state_flat")).readMode.assert()
                    .isEqualTo(TableReadMode.DIRECT)
                val randVerified = checkNotNull(catalog.table("vis_dist", "shop__rand__state_flat"))
                randVerified.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                randVerified.readProblem.assert().contains("shop__rand__state", "rand()")
                val plainVerified = checkNotNull(catalog.table("vis_dist", "shop__plain__state_flat"))
                plainVerified.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                plainVerified.readProblem.assert().contains("shop__plain__state", "does not support FINAL")

                // 3. Drop _state_local while SHOW TABLES holds -> UNSUPPORTED "does not exist" (distinct from hidden).
                execute("DROP TABLE vis_dist.shop__ok__state_local SYNC")
                val absentLocal = checkNotNull(catalog.table("vis_dist", "shop__ok__state_flat"))
                absentLocal.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                absentLocal.readProblem.assert()
                    .contains("vis_dist.shop__ok__state_local", "does not exist")
                    .doesNotContain("not visible")

                // 4. SHOW TABLES-only on wow_catalog refuses with ClickHouseCatalogHiddenException across all paths.
                assertThrows<ClickHouseCatalogHiddenException> {
                    runBlocking { catalog.catalogRows("vis_dist", "shop__ok__state_flat") }
                }.message.assert().contains("vis_dist.wow_catalog", "SELECT")
                val watchFailure = checkNotNull(catalog.watchSnapshot().getValue("vis_dist").failure)
                watchFailure.assert().isInstanceOf(ClickHouseCatalogHiddenException::class.java)
                watchFailure.message.assert().contains("vis_dist.wow_catalog", "SELECT")
            }
        }
}
