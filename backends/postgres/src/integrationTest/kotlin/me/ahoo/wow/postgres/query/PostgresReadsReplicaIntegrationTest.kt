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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import java.time.Duration

/**
 * Live Docker integration test (#10343): a PostgreSQL streaming standby with `pg_wal_replay_pause()` returns the
 * stale snapshot version and reports [StoreQueries.readsReplica] = `true` ([ReadFreshness.UNKNOWN]), while a second
 * pool pointed at the primary returns the newer version and reports `false` ([ReadFreshness.CURRENT]).
 */
class PostgresReadsReplicaIntegrationTest {
    @Test
    fun `standby with paused WAL replay serves stale snapshot with readsReplica true while primary pool sees latest`():
        Unit = runBlocking {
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
                    val type = AggregateType("shop", "item")
                    val ref = type.ref("t1", "item-1")
                    val writer = primaryStore.snapshots("shop")
                    writer.save(snapshot(ref, version = 1, title = "v1")).written.assert().isTrue()

                    val primaryQueries = checkNotNull(primaryStore.facet<StoreQueries>())
                    val standbyQueries = checkNotNull(standbyStore.facet<StoreQueries>())
                    val primaryBinding = checkNotNull(
                        primaryQueries.snapshots(StoreQueryOptions.DEFAULT)?.binding(type),
                    )
                    val standbyBinding = checkNotNull(
                        standbyQueries.snapshots(StoreQueryOptions.DEFAULT)?.binding(type),
                    )
                    val schema = QueryFixtures.schema(type, primaryBinding.storage)

                    // Wait for v1 snapshot to replicate to the standby before pausing WAL replay.
                    awaitStandbyVersion(standbyBinding.backend, schema, 1)

                    standbyQueryPool.connection.use { conn ->
                        conn.prepareStatement("SELECT pg_wal_replay_pause()").use { it.executeQuery().close() }
                    }
                    // Write v2 on the primary while standby replay is paused.
                    writer.save(snapshot(ref, version = 2, title = "v2")).written.assert().isTrue()

                    val primaryReplica = primaryQueries.readsReplica()
                    val standbyReplica = standbyQueries.readsReplica()
                    primaryReplica.assert().isFalse()
                    standbyReplica.assert().isTrue()

                    val primaryGateway = gateway(type, primaryBinding.backend, schema, primaryReplica)
                    val standbyGateway = gateway(type, standbyBinding.backend, schema, standbyReplica)

                    primaryGateway.freshness().freshness.assert().isEqualTo(ReadFreshness.CURRENT)
                    standbyGateway.freshness().freshness.assert().isEqualTo(ReadFreshness.UNKNOWN)
                    primaryBinding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema))
                        .toList().single().path("version").asInt().assert().isEqualTo(2)
                    standbyBinding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema))
                        .toList().single().path("version").asInt().assert().isEqualTo(1)
                }
            }
        }
    }

    private fun gateway(
        type: AggregateType,
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: me.ahoo.wow.query.schema.QueryModelSchema,
        readsReplica: Boolean,
    ): DefaultQueryGateway = DefaultQueryGateway(
        ref = QueryModelRef.Snapshot(type),
        backend = backend,
        schemaProvider = FixedQueryModelSchemaProvider(schema),
        freshness = { if (readsReplica) FreshnessSignal.UNKNOWN else FreshnessSignal.CURRENT },
    )

    private suspend fun awaitStandbyVersion(
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: me.ahoo.wow.query.schema.QueryModelSchema,
        version: Int,
    ) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            val seen = runCatching {
                backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList()
            }.getOrNull().orEmpty()
            if (seen.any { it.path("version").asInt() == version }) return
            delay(50)
        }
        error("Standby did not replicate snapshot version $version within 10s.")
    }

    private fun snapshot(ref: me.ahoo.wow.api.aggregate.AggregateRef, version: Int, title: String): SnapshotRecord =
        SnapshotRecord.of(
            ref = ref,
            version = version,
            schemaFingerprint = "0123456789abcdef",
            state = """{"title":"$title"}""",
            firstEventTime = 1_000L,
            lastEventTime = 1_000L + version,
            stateRevision = 1,
            epoch = 1,
            appendId = "append-$version",
        )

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
