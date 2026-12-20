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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.images.builder.Transferable
import java.util.concurrent.TimeUnit

/**
 * A `wow_catalog` an operator keeps as a `Distributed` table over a local one: a row reaches the shard over the
 * cluster's own connection, as an account of the cluster's, and its writer is still the account that inserted it. The
 * server is a cluster of itself, reached by another address than its own, so that nothing is written in place.
 */
class ClickHouseCatalogClusterTest {
    @Test
    fun `the sink's rows reach the shard as its own, and a row that says another writer does not`(): Unit = runTest {
        WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .withCopyToContainer(Transferable.of(CLUSTER), "/etc/clickhouse-server/config.d/cluster.xml")
            .use { container ->
                container.start()
                Client.Builder().addEndpoint(container.httpUrl).setUsername(container.username)
                    .setPassword(container.password).serverSetting("distributed_foreground_insert", "1").build()
                    .use { client -> writeThroughDistributed(client, container.username) }
            }
    }

    private suspend fun writeThroughDistributed(client: Client, me: String) {
        fun execute(sql: String) = client.execute(sql).get(1, TimeUnit.MINUTES).close()
        execute("CREATE USER cluster_account IDENTIFIED BY 'cluster'")
        execute("GRANT INSERT, SELECT ON default.* TO cluster_account")
        val local = ClickHouseCatalog.ddl("default").replace("`${ClickHouseCatalog.TABLE}`", "`catalog_local`")
        execute(local.replace(Regex(",\n +CONSTRAINT .*"), ""))
        listOf("by_password", "by_secret").forEach { cluster ->
            execute("DROP TABLE IF EXISTS default.${ClickHouseCatalog.TABLE}")
            execute(
                "CREATE TABLE default.${ClickHouseCatalog.TABLE} AS default.catalog_local " +
                    "ENGINE = Distributed('$cluster', default, catalog_local)",
            )
            execute("TRUNCATE TABLE default.catalog_local")
            val statements = ClientStatements(client)
            val table = "`default`.`${ClickHouseCatalog.TABLE}`"
            val row = ClickHouseCatalog.rowOf("default", ENTRY, "00000000-0000-0000-0000-000000000001")
            val engine = checkNotNull(statements.engine("default", ClickHouseCatalog.TABLE))
            engine.table.assert().isEqualTo("`default`.`catalog_local`")
            val constraint = ClickHouseCatalog.WRITER_CONSTRAINT
            // Before the constraint and with it: the writer a shard holds is the account that inserted, not the cluster's.
            repeat(2) { round ->
                statements.insert(table, "$row\n".toByteArray(), "catalog:$cluster-$round")
                client.queryAll("SELECT DISTINCT writer FROM default.catalog_local").map { it.getString("writer") }
                    .assert().describedAs("$cluster, round $round").containsExactly(me)
                execute(ClickHouseCatalog.addWriterConstraint("default", engine.copy(cluster = null)))
                val definition = statements.definition("default", ClickHouseCatalog.TABLE).orEmpty()
                ClickHouseCatalog.checksWriter(definition).assert().isTrue()
            }
            client.queryAll("SELECT count() AS n FROM default.catalog_local").single().getLong("n").assert()
                .isEqualTo(2)
            assertThrows<Exception> {
                execute(
                    "INSERT INTO $table (`table`, writer) SETTINGS insert_allow_materialized_columns = 1 " +
                        "VALUES ('t', 'x')",
                )
            }.stackTraceToString().assert().contains(constraint)
        }
    }

    private companion object {
        val ENTRY = CatalogEntry(
            table = "crm__member__state",
            role = CatalogEntries.STATE,
            service = "crm",
            context = "crm",
            aggregate = "member",
            ownership = "tenant",
            tenantColumn = "tenant_id",
            ownerColumn = "",
            spaceColumn = "space_id",
            sensitive = emptyList(),
            references = emptyList(),
            eventRevisions = emptyMap(),
            columnsHash = "",
        )

        /** Another address of the server's own than `localhost`, which it writes to in place. */
        private const val SHARD = "<shard><internal_replication>true</internal_replication><replica><host>127.0.0.2</host>" +
            "<port>9000</port><user>cluster_account</user>"

        /** A cluster whose nodes know each other by an account's password, and one by a shared secret. */
        const val CLUSTER = "<clickhouse><listen_host>0.0.0.0</listen_host><remote_servers>" +
            "<by_password>$SHARD<password>cluster</password></replica></shard></by_password>" +
            "<by_secret><secret>between-nodes</secret>$SHARD</replica></shard></by_secret>" +
            "</remote_servers></clickhouse>"
    }
}
