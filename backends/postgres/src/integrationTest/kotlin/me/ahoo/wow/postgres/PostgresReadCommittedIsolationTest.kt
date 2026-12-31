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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies #8446 against real PostgreSQL: even when the database/role/pool defaults to `REPEATABLE READ` or
 * `SERIALIZABLE`, write connections pin `READ COMMITTED` so contended counter-row bumps and batched writes succeed
 * without `40001` serialization failures, and return connections with their original isolation level intact.
 */
class PostgresReadCommittedIsolationTest {
    private fun poolWithDefault(isolationSql: String, jdbcIsolation: String): Pair<HikariDataSource, String> {
        val schema = "iso_" + UUID.randomUUID().toString().replace("-", "").take(12)
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA $schema") }
        }
        val container = WowContainers.postgres
        val url = container.jdbcUrl
        val pool = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
                username = container.username
                password = container.password
                connectionInitSql = "SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL $isolationSql"
                transactionIsolation = jdbcIsolation
                maximumPoolSize = 8
                minimumIdle = 0
            },
        )
        return pool to schema
    }

    private suspend fun saveSideBySide(store: PostgresCheckpointStore, group: CheckpointGroup) {
        coroutineScope {
            (1..8).map { step ->
                async(Dispatchers.IO) { store.saveAll(group, listOf(Checkpoint.of("sub", 0, step.toLong()))) }
            }.awaitAll()
        }
        store.loadCheckpoint(group, "sub", 0)?.position.assert().isEqualTo(8L)
    }

    /** First checkpoints of the same keys side by side: one wins, and every one is answered its rows. */
    private suspend fun beginSideBySide(store: PostgresCheckpointStore, group: CheckpointGroup, level: String) {
        val answers = coroutineScope {
            (1..8).map { step ->
                async(Dispatchers.IO) {
                    store.begin(group, (1..4).map { Checkpoint.of("first", it, step.toLong()) }).toSet()
                }
            }.awaitAll()
        }
        answers.toSet().assert().describedAs(level).hasSize(1)
        store.list(group, "first").toSet().assert().isEqualTo(answers.first())
    }

    @Test
    fun `contended appends, group appends, checkpoints and leases succeed under REPEATABLE READ and SERIALIZABLE pools`(): Unit =
        runBlocking {
            listOf(
                Triple("REPEATABLE READ", "TRANSACTION_REPEATABLE_READ", Connection.TRANSACTION_REPEATABLE_READ),
                Triple("SERIALIZABLE", "TRANSACTION_SERIALIZABLE", Connection.TRANSACTION_SERIALIZABLE),
            ).forEach { (sqlName, jdbcName, expectedLevel) ->
                val (pool, _) = poolWithDefault(sqlName, jdbcName)
                pool.use { dataSource ->
                    val context = PostgresFixture.newContext("iso")
                    val type = AggregateType(context, "order")
                    val log = PostgresEventLog(dataSource, context, partitions = 1).also {
                        it.createSchema()
                        it.createTable("order")
                    }
                    // Contend on partition 0's single counter row from 8 coroutines simultaneously.
                    val singleOutcomes = (1..24).map { idx ->
                        async(Dispatchers.IO) {
                            log.append(stream(type, "s-$idx", "req-s-$idx"))
                        }
                    }.awaitAll()
                    singleOutcomes.forEach { outcome ->
                        outcome.assert().describedAs("$sqlName single append")
                            .isInstanceOf(AppendOutcome.Committed::class.java)
                    }

                    // Contended appendAll batches on the same counter row also commit with zero 40001 failures.
                    val groupOutcomes = (1..8).map { batch ->
                        async(Dispatchers.IO) {
                            log.appendAll(
                                (1..3).map { item ->
                                    Append(stream(type, "g-$batch-$item", "req-g-$batch-$item"))
                                },
                            )
                        }
                    }.awaitAll().flatten()
                    groupOutcomes.forEach { outcome ->
                        outcome.assert().describedAs("$sqlName group append")
                            .isInstanceOf(AppendOutcome.Committed::class.java)
                    }

                    // Batched checkpoints in explicit transactions pin READ COMMITTED.
                    val checkpoints = PostgresCheckpointStore(dataSource).also { it.createSchema() }
                    val group = CheckpointGroup.of(LeaseGroup.of("svc", "grp"))
                    saveSideBySide(checkpoints, group)
                    beginSideBySide(checkpoints, group, sqlName)

                    // Lease store pins READ COMMITTED on its held connection and restores isolation on close.
                    PostgresLeaseStore(dataSource).also { it.createSchema() }.use { leases ->
                        leases.acquire(LeaseGroup.of("svc", "grp"), 0, "node-1", 30.seconds)
                            .assert().isNotNull()
                    }

                    // The pool's connection returns to the next borrower with its configured isolation restored.
                    dataSource.connection.use { conn ->
                        conn.transactionIsolation.assert().describedAs("restored $sqlName").isEqualTo(expectedLevel)
                        conn.createStatement().use { st ->
                            st.executeQuery("SELECT current_setting('transaction_isolation')").use { rows ->
                                rows.next()
                                rows.getString(1).assert().isEqualTo(sqlName.lowercase())
                            }
                        }
                    }
                }
            }
        }

    private fun stream(type: AggregateType, id: String, requestId: String): EventStreamRecord = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = 1,
        requestId = requestId,
        commandId = "cmd-$id",
        commandType = "CreateOrder",
        events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
        commitTime = 1_000L,
        scope = Scope.NONE,
        appendId = "append-$requestId",
    )
}
