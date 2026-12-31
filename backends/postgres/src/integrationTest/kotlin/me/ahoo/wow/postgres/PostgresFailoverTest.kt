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

package me.ahoo.wow.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * A commit on PostgreSQL outlives the promotion of a synchronous standby (#10383).
 *
 * Uses two dedicated PostgreSQL containers on a private network (primary + synchronous streaming standby). During
 * concurrent single and group appends, the standby is cut off (`primary_conninfo` emptied and reloaded), the test
 * observes active appends blocking on `SyncRep`, the primary is killed (`SIGKILL`), and the standby is promoted
 * (`pg_promote`): every acknowledged commit is present on the promoted standby at its version, every unknown append
 * appears once or not at all, and no unwritable append landed.
 */
class PostgresFailoverTest {
    @Test
    fun `single and group commits outlive the promotion of a synchronous standby`(): Unit = runBlocking {
        Network.newNetwork().use { network ->
            primaryContainer(network).use { primary ->
                primary.start()
                allowReplication(primary)
                standbyContainer(network).use { standby ->
                    standby.start()
                    val primaryUrl = primary.jdbcUrl
                    val standbyUrl = "jdbc:postgresql://${standby.host}:${standby.getMappedPort(PG_PORT)}/$DB"
                    awaitStandbyReady(standbyUrl)
                    enableSynchronousStandby(primaryUrl)
                    awaitSyncStreaming(primaryUrl)

                    val context = PostgresFixture.newContext("pg-failover")
                    val type = AggregateType(context, "order")
                    val run = appendAcross(primary, primaryUrl, standbyUrl, context, type)
                    verifyPromoted(standbyUrl, context, type, run)
                }
            }
        }
    }

    private fun primaryContainer(network: Network): PostgreSQLContainer =
        PostgreSQLContainer(WowContainers.POSTGRES_IMAGE)
            .withNetwork(network)
            .withNetworkAliases(PRIMARY_ALIAS)
            .withDatabaseName(DB)
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withCommand(
                "postgres",
                "-c", "wal_level=replica",
                "-c", "max_wal_senders=4",
                "-c", "max_replication_slots=4",
                "-c", "synchronous_commit=on",
                "-c", "listen_addresses=*",
            )

    private fun standbyContainer(network: Network): GenericContainer<*> =
        GenericContainer(DockerImageName.parse(WowContainers.POSTGRES_IMAGE))
            .withNetwork(network)
            .withNetworkAliases(STANDBY_ALIAS)
            .withExposedPorts(PG_PORT)
            .withEnv("PGDATA", "/var/lib/postgresql/data")
            .withCreateContainerCmdModifier { cmd ->
                cmd.withEntrypoint(
                    "sh",
                    "-ec",
                    """
                    if command -v su-exec >/dev/null 2>&1; then RUN_AS="su-exec postgres"; else RUN_AS="gosu postgres"; fi
                    mkdir -p "${'$'}PGDATA"
                    chown -R postgres:postgres "${'$'}PGDATA"
                    chmod 700 "${'$'}PGDATA"
                    rm -rf "${'$'}PGDATA"/*
                    until PGPASSWORD=$PASSWORD ${'$'}RUN_AS pg_basebackup -h $PRIMARY_ALIAS -p $PG_PORT -U $USER -D "${'$'}PGDATA" -Fp -Xs -P -R; do
                      sleep 0.2
                    done
                    sed -i "s|primary_conninfo = '\(.*\)'|primary_conninfo = '\1 application_name=$STANDBY_NAME'|" "${'$'}PGDATA/postgresql.auto.conf"
                    exec ${'$'}RUN_AS postgres -c hot_standby=on -c listen_addresses=*
                    """.trimIndent(),
                )
            }
            .waitingFor(Wait.forListeningPort())

    private data class FailoverRun(
        val committed: MutableSet<String>,
        val unknown: Set<String>,
        val failed: Set<String>,
        val blockedOnSyncRep: Boolean,
    )

    private suspend fun appendAcross(
        primary: PostgreSQLContainer,
        primaryUrl: String,
        standbyUrl: String,
        context: String,
        type: AggregateType,
    ): FailoverRun {
        val committed = ConcurrentHashMap.newKeySet<String>()
        val unknown = ConcurrentHashMap.newKeySet<String>()
        val failed = ConcurrentHashMap.newKeySet<String>()
        val primaryKilled = AtomicBoolean(false)
        var blockedOnSyncRep = false

        pool(primaryUrl).use { primaryPool ->
            val log = PostgresEventLog(
                primaryPool,
                context,
                1,
                options = PostgresEventLogOptions(appendTimeout = APPEND_TIMEOUT),
            ).also {
                it.createSchema()
                it.createTable(type.name)
            }

            coroutineScope {
                val writers = (0 until WRITERS).map { writer ->
                    async(Dispatchers.IO) {
                        for (round in 0 until MAX_ROUNDS) {
                            if (primaryKilled.get()) break
                            val singleId = "s-$writer-$round"
                            record(singleId, log.append(stream(type, singleId)), committed, unknown, failed)
                            if (primaryKilled.get()) break
                            val g1 = "g-$writer-$round-a"
                            val g2 = "g-$writer-$round-b"
                            val group = log.appendAll(
                                listOf(Append.of(stream(type, g1)), Append.of(stream(type, g2))),
                            )
                            record(g1, group[0], committed, unknown, failed)
                            record(g2, group[1], committed, unknown, failed)
                        }
                    }
                }
                withTimeout(SETUP_TIMEOUT) {
                    while (!hasSingleAndGroupCommits(committed)) delay(POLL_MS)
                }
                cutOffStandby(standbyUrl)
                // Wait until at least one writer blocks on SyncRep against the cut-off standby:
                // proves appends crossed the cut (and fails fast under synchronous_commit=local).
                blockedOnSyncRep = awaitSyncRepWaiter(primaryUrl)
                killPrimary(primary)
                primaryKilled.set(true)
                promoteStandby(standbyUrl)
                writers.awaitAll()
            }
        }
        return FailoverRun(committed, unknown, failed, blockedOnSyncRep)
    }

    private fun hasSingleAndGroupCommits(committed: Set<String>): Boolean =
        committed.size >= MIN_COMMITS_BEFORE_CUT &&
            committed.any { it.startsWith("s-") } &&
            committed.any { it.startsWith("g-") }

    private suspend fun verifyPromoted(
        standbyUrl: String,
        context: String,
        type: AggregateType,
        run: FailoverRun,
    ) {
        run.committed.any { it.startsWith("s-") }.assert().isTrue()
        run.committed.any { it.startsWith("g-") }.assert().isTrue()

        pool(standbyUrl).use { promotedPool ->
            val promotedLog = PostgresEventLog(
                promotedPool,
                context,
                1,
                options = PostgresEventLogOptions(appendTimeout = APPEND_TIMEOUT),
            )
            promotedLog.append(stream(type, AFTER))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            run.committed += AFTER

            val tailed = withTimeout(TAIL_TIMEOUT) {
                promotedLog.tail(0).map { it.stream.ref.id }.transformWhile { id ->
                    emit(id)
                    id != AFTER
                }.toList()
            }
            tailed.toSet().size.assert().isEqualTo(tailed.size)
            tailed.toSet().assert().containsAll(run.committed)
            run.blockedOnSyncRep.assert().isTrue()
            run.unknown.isNotEmpty().assert().isTrue()
            (tailed.toSet() - run.committed).assert().allMatch { it in run.unknown }
            tailed.filter { it in run.failed }.assert().isEmpty()
            run.committed.forEach { id ->
                promotedLog.read(type.ref("tenant", id)).toList().map { it.version }
                    .assert().containsExactly(1)
            }
        }
    }

    private fun allowReplication(primary: PostgreSQLContainer) {
        val result = primary.execInContainer(
            "sh",
            "-ec",
            """
            echo "host replication all all scram-sha-256" >> "${'$'}PGDATA/pg_hba.conf"
            echo "host all all all scram-sha-256" >> "${'$'}PGDATA/pg_hba.conf"
            """.trimIndent(),
        )
        check(result.exitCode == 0) { "Failed to update pg_hba.conf: ${result.stderr}" }
        execSql(primary.jdbcUrl, "SELECT pg_reload_conf()")
    }

    private suspend fun awaitStandbyReady(standbyUrl: String) = withTimeout(SETUP_TIMEOUT) {
        while (true) {
            val ready = runCatching { queryBoolean(standbyUrl, "SELECT pg_is_in_recovery()") }.getOrNull()
            if (ready == true) break
            delay(POLL_MS)
        }
    }

    private fun enableSynchronousStandby(primaryUrl: String) {
        execSql(
            primaryUrl,
            "ALTER SYSTEM SET synchronous_standby_names = '$STANDBY_NAME'",
            "SELECT pg_reload_conf()",
        )
    }

    private suspend fun awaitSyncStreaming(primaryUrl: String) = withTimeout(SETUP_TIMEOUT) {
        while (true) {
            val synced = runCatching {
                queryBoolean(
                    primaryUrl,
                    "SELECT EXISTS (SELECT 1 FROM pg_stat_replication " +
                        "WHERE application_name = '$STANDBY_NAME' AND state = 'streaming' AND sync_state = 'sync')",
                )
            }.getOrNull()
            if (synced == true) break
            delay(POLL_MS)
        }
    }

    private suspend fun cutOffStandby(standbyUrl: String) {
        execSql(
            standbyUrl,
            "ALTER SYSTEM SET primary_conninfo = ''",
            "SELECT pg_reload_conf()",
        )
        withTimeout(SETUP_TIMEOUT) {
            while (queryLong(standbyUrl, "SELECT count(*) FROM pg_stat_wal_receiver") != 0L) {
                delay(POLL_MS)
            }
        }
    }

    private suspend fun awaitSyncRepWaiter(primaryUrl: String): Boolean =
        withTimeoutOrNull(SYNC_REP_WAIT_TIMEOUT) {
            while (
                queryLong(
                    primaryUrl,
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'SyncRep'",
                ) == 0L
            ) {
                delay(POLL_MS)
            }
            true
        } ?: false

    private fun killPrimary(primary: PostgreSQLContainer) {
        primary.dockerClient.killContainerCmd(primary.containerId).exec()
    }

    private suspend fun promoteStandby(standbyUrl: String) {
        execSql(standbyUrl, "SELECT pg_promote(false)")
        withTimeout(SETUP_TIMEOUT) {
            while (queryBoolean(standbyUrl, "SELECT pg_is_in_recovery()")) {
                delay(POLL_MS)
            }
        }
    }

    private fun pool(jdbcUrl: String): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            username = USER
            password = PASSWORD
            maximumPoolSize = WRITERS + 2
            connectionTimeout = POOL_CONNECT_MS
            addDataSourceProperty("connectTimeout", JDBC_CONNECT_SECONDS)
            addDataSourceProperty("socketTimeout", JDBC_SOCKET_SECONDS)
        },
    )

    private fun adminProperties(): Properties = Properties().apply {
        setProperty("user", USER)
        setProperty("password", PASSWORD)
        setProperty("connectTimeout", JDBC_CONNECT_SECONDS)
        setProperty("socketTimeout", JDBC_SOCKET_SECONDS)
    }

    private fun execSql(jdbcUrl: String, vararg statements: String) {
        DriverManager.getConnection(jdbcUrl, adminProperties()).use { connection ->
            connection.createStatement().use { statement ->
                statements.forEach(statement::execute)
            }
        }
    }

    private fun queryBoolean(jdbcUrl: String, sql: String): Boolean =
        DriverManager.getConnection(jdbcUrl, adminProperties()).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }

    private fun queryLong(jdbcUrl: String, sql: String): Long =
        DriverManager.getConnection(jdbcUrl, adminProperties()).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    private fun record(
        id: String,
        outcome: AppendOutcome,
        committed: MutableSet<String>,
        unknown: MutableSet<String>,
        failed: MutableSet<String>,
    ) {
        when {
            outcome is AppendOutcome.Committed -> committed += id
            outcome is AppendOutcome.Unknown -> unknown += id
            outcome is AppendOutcome.Unwritable && outcome.cause is StorageUnavailableException -> failed += id
            else -> throw AssertionError("$id: unexpected append outcome $outcome")
        }
    }

    private fun stream(type: AggregateType, id: String) = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = 1,
        commandId = "command-$id",
        requestId = "request-$id",
        commandType = "${type.context}.order.Create",
        commitTime = 1L,
        events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    private companion object {
        const val PRIMARY_ALIAS = "pg-primary"
        const val STANDBY_ALIAS = "pg-standby"
        const val STANDBY_NAME = "standby1"
        const val DB = "test"
        const val USER = "test"
        const val PASSWORD = "test"
        val PG_PORT = PostgreSQLContainer.POSTGRESQL_PORT
        const val AFTER = "after"
        const val WRITERS = 4
        const val MAX_ROUNDS = 10_000
        const val MIN_COMMITS_BEFORE_CUT = 6
        const val POLL_MS = 50L
        const val POOL_CONNECT_MS = 3_000L
        const val JDBC_CONNECT_SECONDS = "2"
        const val JDBC_SOCKET_SECONDS = "3"
        val APPEND_TIMEOUT = 3.seconds
        val SYNC_REP_WAIT_TIMEOUT = 2.seconds
        val SETUP_TIMEOUT = 30.seconds
        val TAIL_TIMEOUT = 30.seconds
    }
}
