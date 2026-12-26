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

package me.ahoo.wow.spring.boot.query

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.freshness.ReadFreshnessSampler
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import java.time.Duration

/**
 * End-to-end HTTP host test (#10343): a Spring Boot host whose PostgreSQL `query-data-source` points at a streaming
 * standby with `pg_wal_replay_pause()` returns the stale snapshot version with `Wow-Freshness: unknown`, while a host
 * whose `query-data-source` is a second pool on the primary returns the latest version with `Wow-Freshness: current`.
 */
class HostPostgresReplicaFreshnessIntegrationTest {
    private val account = AggregateType(BANK, "account")

    @Test
    fun `query through paused PostgreSQL standby answers stale snapshot with Wow-Freshness unknown while second primary pool answers current`() {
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
                    verifyOverHttp(primary, standby)
                } finally {
                    standby.stop()
                }
            } finally {
                primary.stop()
            }
        }
    }

    private fun verifyOverHttp(primary: GenericContainer<*>, standby: GenericContainer<*>) {
        val primaryUrl = "jdbc:postgresql://${primary.host}:${primary.getMappedPort(5432)}/wow"
        val standbyUrl = "jdbc:postgresql://${standby.host}:${standby.getMappedPort(5432)}/wow"
        val list = """{"kind":"list","filter":{"op":"match-all"}}"""

        val accountId: String
        startHost(
            "wow.log.partitions" to 1,
            "wow.stores.main.type" to "postgres",
            "wow.stores.main.data-source" to "appends",
            "wow.stores.main.query-data-source" to "reads",
            "test.pg.write.url" to primaryUrl,
            "test.pg.read.url" to standbyUrl,
            sources = listOf(HostTestApp::class.java, SplitPostgresDataSources::class.java),
        ).use { standbyHost ->
            val opened = standbyHost.post("/bank/account/open-account", """{"owner":"replica"}""").body!!
            accountId = opened["ref"]["id"].asString()
            val tenantId = opened["ref"]["tenantId"].asString()
            awaitUntil { !standbyHost.node.snapshotStatus.rebuilding(account) }
            // Wait until v1 snapshot has replicated to the standby before pausing WAL replay.
            awaitUntil {
                val resp = standbyHost.post("/bank/account/snapshot/query", list)
                val rows = resp.body?.get("list")
                resp.status == 200 && rows != null && rows.size() == 1 && rows[0]["version"].asInt() == 1
            }
            standbyHost.context.getBean("reads", HikariDataSource::class.java).connection.use { conn ->
                conn.prepareStatement("SELECT pg_wal_replay_pause()").use { it.executeQuery().close() }
            }
            // Commit v2 on the primary while standby replay is paused.
            standbyHost.post("/bank/account/$accountId/deposit", """{"amount":50}""").status.assert().isEqualTo(200)
            awaitUntil {
                runBlocking {
                    checkNotNull(standbyHost.node.contexts.getValue(BANK).backends.snapshots).primary
                        .load(account.ref(tenantId, accountId))?.version == 2
                }
            }
            runBlocking { standbyHost.context.getBean(ReadFreshnessSampler::class.java).sample() }
            standbyHost.post("/bank/account/snapshot/query", list).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
                answer.body!!["list"].single()["version"].asInt().assert().isEqualTo(1)
            }
        }

        startHost(
            "wow.log.partitions" to 1,
            "wow.stores.main.type" to "postgres",
            "wow.stores.main.data-source" to "appends",
            "wow.stores.main.query-data-source" to "reads",
            "test.pg.write.url" to primaryUrl,
            "test.pg.read.url" to primaryUrl,
            sources = listOf(HostTestApp::class.java, SplitPostgresDataSources::class.java),
        ).use { primaryHost ->
            awaitUntil { !primaryHost.node.snapshotStatus.rebuilding(account) }
            runBlocking { primaryHost.context.getBean(ReadFreshnessSampler::class.java).sample() }
            primaryHost.post("/bank/account/snapshot/query", list).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
                answer.body!!["list"].single()["version"].asInt().assert().isEqualTo(2)
            }
        }
    }

    private fun awaitUntil(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        condition().assert().isTrue()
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
}

@Configuration(proxyBeanMethods = false)
private class SplitPostgresDataSources {
    @Bean(destroyMethod = "close")
    fun appends(environment: Environment): HikariDataSource =
        hikari(environment.getRequiredProperty("test.pg.write.url"))

    @Bean(destroyMethod = "close")
    fun reads(environment: Environment): HikariDataSource =
        hikari(environment.getRequiredProperty("test.pg.read.url"))

    private fun hikari(url: String): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = url
            username = "wow"
            password = "wow"
            maximumPoolSize = 4
        },
    )
}
