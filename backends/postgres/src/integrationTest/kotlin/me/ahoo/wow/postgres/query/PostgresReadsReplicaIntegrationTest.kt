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

package me.ahoo.wow.postgres.query

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import java.time.Duration

/**
 * Live Docker integration test (#10343): a PostgreSQL streaming standby with `pg_wal_replay_pause()` reports
 * [StoreQueries.readsReplica] = `true`, while a second pool pointed at the primary reports `false`.
 */
class PostgresReadsReplicaIntegrationTest {
    @Test
    fun `standby with paused WAL replay reports readsReplica true while primary pool reports false`(): Unit =
        runBlocking {
            Network.newNetwork().use { network ->
                val primary = primaryContainer(network)
                val standby = standbyContainer(network)
                primary.start()
                try {
                    val reload = primary.execInContainer(
                        "sh",
                        "-c",
                        "echo 'host replication wow all trust' >> /var/lib/postgresql/data/pg_hba.conf && " +
                            "gosu postgres pg_ctl reload -D /var/lib/postgresql/data",
                    )
                    reload.exitCode.assert().withFailMessage { reload.stderr }.isEqualTo(0)
                    standby.start()
                    try {
                        verifyPrimaryAndStandby(primary, standby)
                    } finally {
                        standby.stop()
                    }
                } finally {
                    primary.stop()
                }
            }
        }

    private suspend fun verifyPrimaryAndStandby(primary: GenericContainer<*>, standby: GenericContainer<*>) {
        val primaryUrl = "jdbc:postgresql://${primary.host}:${primary.getMappedPort(5432)}/wow"
        val standbyUrl = "jdbc:postgresql://${standby.host}:${standby.getMappedPort(5432)}/wow"
        hikari(primaryUrl).use { writePool ->
            hikari(primaryUrl).use { primaryQueryPool ->
                hikari(standbyUrl).use { standbyQueryPool ->
                    standbyQueryPool.connection.use { conn ->
                        conn.prepareStatement("SELECT pg_wal_replay_pause()").use { it.executeQuery().close() }
                    }
                    // Commit a write on the primary while standby WAL replay is paused so the standby is genuinely behind.
                    writePool.connection.use { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.execute("CREATE TABLE IF NOT EXISTS replica_probe_check (id INT PRIMARY KEY)")
                            stmt.execute("INSERT INTO replica_probe_check (id) VALUES (1) ON CONFLICT DO NOTHING")
                        }
                    }
                    primaryQueryPool.connection.use { conn ->
                        conn.prepareStatement("SELECT count(*) FROM replica_probe_check").use { query ->
                            query.executeQuery().use { rs ->
                                rs.next().assert().isTrue()
                                rs.getInt(1).assert().isEqualTo(1)
                            }
                        }
                    }
                    standbyQueryPool.connection.use { conn ->
                        conn.prepareStatement("SELECT pg_is_wal_replay_paused()").use { query ->
                            query.executeQuery().use { rs ->
                                rs.next().assert().isTrue()
                                rs.getBoolean(1).assert().isTrue()
                            }
                        }
                    }
                    val primaryStore = PostgresStore(
                        StoreConfig.of("primary", PostgresStoreProvider.TYPE),
                        writePool,
                        primaryQueryPool,
                    )
                    val standbyStore = PostgresStore(
                        StoreConfig.of("standby", PostgresStoreProvider.TYPE),
                        writePool,
                        standbyQueryPool,
                    )
                    checkNotNull(primaryStore.facet<StoreQueries>()).readsReplica().assert().isFalse()
                    checkNotNull(standbyStore.facet<StoreQueries>()).readsReplica().assert().isTrue()
                }
            }
        }
    }

    private fun primaryContainer(network: Network): GenericContainer<*> = GenericContainer(WowContainers.POSTGRES_IMAGE)
        .withNetwork(network)
        .withNetworkAliases("pg-primary")
        .withExposedPorts(5432)
        .withEnv("POSTGRES_USER", "wow")
        .withEnv("POSTGRES_PASSWORD", "wow")
        .withEnv("POSTGRES_DB", "wow")
        .withEnv("POSTGRES_HOST_AUTH_METHOD", "trust")
        .withCommand(
            "postgres",
            "-c",
            "wal_level=replica",
            "-c",
            "max_wal_senders=4",
            "-c",
            "hot_standby=on",
        )
        .waitingFor(
            Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2)
                .withStartupTimeout(Duration.ofSeconds(60)),
        )

    private fun standbyContainer(network: Network): GenericContainer<*> = GenericContainer(WowContainers.POSTGRES_IMAGE)
        .withNetwork(network)
        .withExposedPorts(5432)
        .withEnv("PGPASSWORD", "wow")
        .withCreateContainerCmdModifier { cmd ->
            cmd.withEntrypoint(
                "sh",
                "-c",
                "rm -rf /var/lib/postgresql/data/* && " +
                    "chown postgres:postgres /var/lib/postgresql/data && " +
                    "chmod 700 /var/lib/postgresql/data && " +
                    "gosu postgres pg_basebackup -h pg-primary -p 5432 -U wow " +
                    "-D /var/lib/postgresql/data -Fp -Xs -R && " +
                    "exec docker-entrypoint.sh postgres -c hot_standby=on",
            )
        }
        .waitingFor(
            Wait.forLogMessage(".*database system is ready to accept read-only connections.*\\n", 1)
                .withStartupTimeout(Duration.ofSeconds(60)),
        )

    private fun hikari(url: String): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = url
            username = "wow"
            password = "wow"
            maximumPoolSize = 2
        },
    )
}
