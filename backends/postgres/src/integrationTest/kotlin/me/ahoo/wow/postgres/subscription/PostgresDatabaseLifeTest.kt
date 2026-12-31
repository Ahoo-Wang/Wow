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

package me.ahoo.wow.postgres.subscription

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.AsynchronousCommitException
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.store.CoveredSnapshots
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID
import javax.sql.DataSource

/**
 * The crash-life of the database ([PostgresDatabaseLife], #10968): named once, kept by a clean restart and ended by
 * every crash; the checkpoints that cover snapshots saved in it alone; and its table refused, whatever the ddl, where
 * it could not tell a crash. The crashes are of a PostgreSQL of the test's own ([CrashedPostgres]).
 */
class PostgresDatabaseLifeTest {
    @Test
    fun `nodes that ask for the life at once agree on its name, each life of its own`(): Unit = runBlocking {
        PostgresFixture.isolated("life_race").use { pool ->
            pool.maximumPoolSize = NODES
            PostgresDatabaseLife(pool).createSchema()
            val lives = (1..ROUNDS).map {
                // Emptied as a crash empties it, so that every node finds no name.
                execute(pool, "TRUNCATE ${PostgresDatabaseLife.TABLE}")
                coroutineScope {
                    (1..NODES).map { async(Dispatchers.IO) { PostgresDatabaseLife(pool).life() } }.awaitAll()
                }.distinct().single()
            }
            lives.distinct().assert().hasSize(ROUNDS)
        }
    }

    @Test
    fun `a covered checkpoint is saved in its life, and nothing of it in another`(): Unit = runBlocking {
        PostgresFixture.isolated("life_guard").use { pool ->
            val store = store(pool)
            val covering = store.covering("shop")
            store.snapshots("shop")
            store.checkpoints
            store.createSchemas()
            val life = covering.life()
            covering.saveAll(life, GROUP, listOf(at(0, 3))).assert().isTrue()
            covering.saveAll(life, GROUP, emptyList()).assert().isTrue()

            execute(pool, "TRUNCATE ${PostgresDatabaseLife.TABLE}")
            // Neither the row there moves, nor is the one missing made; before the next life has a name, and after.
            covering.saveAll(life, GROUP, listOf(at(0, 9), at(1, 4))).assert().isFalse()
            val next = covering.life()
            next.assert().isNotEqualTo(life)
            covering.saveAll(life, GROUP, listOf(at(0, 9), at(1, 4))).assert().isFalse()
            store.checkpoints.loadCheckpoint(GROUP, SUBSCRIPTION, 0)?.position.assert().isEqualTo(3)
            store.checkpoints.loadCheckpoint(GROUP, SUBSCRIPTION, 1).assert().isNull()

            covering.saveAll(next, GROUP, listOf(at(0, 9), at(1, 4))).assert().isTrue()
            store.checkpoints.loadCheckpoint(GROUP, SUBSCRIPTION, 0)?.position.assert().isEqualTo(9)
            store.checkpoints.loadCheckpoint(GROUP, SUBSCRIPTION, 1)?.position.assert().isEqualTo(4)
        }
    }

    @Test
    fun `a clean restart keeps the life, and every crash ends it, its table and record kept`(): Unit = runBlocking {
        CrashedPostgres().use { postgres ->
            var life = postgres.pooled { pool ->
                PostgresDatabaseLife(pool).also { it.createSchema() }.life()
            }
            postgres.restart()
            postgres.pooled { PostgresDatabaseLife(it).life() }.assert().isEqualTo(life)

            // One backend killed: every other is started again, but the server is not, by its own account.
            val started = postgres.pooled(::startTime)
            postgres.killBackend()
            val afterBackend = postgres.pooled { PostgresDatabaseLife(it).life() }
            postgres.pooled(::startTime).assert().isEqualTo(started)
            afterBackend.assert().isNotEqualTo(life)
            life = afterBackend

            postgres.killServer()
            postgres.pooled(::startTime).assert().isNotEqualTo(started)
            postgres.pooled {
                // The table and its record outlived the crash, only the row did not.
                PostgresDatabaseLife(it, ddl = Ddl.VALIDATE).createSchema()
                PostgresDatabaseLife(it).life().assert().isNotEqualTo(life)
            }
        }
    }

    @Test
    fun `a save the store refuses waits for the flush of the version it met`(): Unit = runBlocking {
        CrashedPostgres().use { postgres ->
            postgres.pooled { pool ->
                val snapshots = PostgresSnapshotStore(pool, "shop").also { it.covered = true }
                snapshots.save(snapshot("table")).written.assert().isTrue()
                // A batch whose WAL is not flushed yet, as the WAL writer may do at any time: should it, the next.
                val (id, end) = (1..ATTEMPTS).firstNotNullOf { attempt ->
                    snapshots.saveAll(listOf(snapshot("o-$attempt"))).single()
                        .assert().isEqualTo(SnapshotSaveOutcome.Written)
                    val end = insertedTo(pool)
                    ("o-$attempt" to end).takeIf { flushedBefore(pool, end) }
                }
                // What a parked entry's retry does: it writes nothing, but the row it finds is durable once it returns.
                snapshots.save(snapshot(id)).written.assert().isFalse()
                flushedBefore(pool, end).assert().isFalse()
            }
        }
    }

    @Test
    fun `on connections that commit without waiting neither the life is read nor a checkpoint saved`(): Unit =
        runBlocking {
            PostgresFixture.isolated("life_asynchronous").use { pool ->
                val ready = store(pool)
                val life = ready.covering("shop").let { covering ->
                    ready.snapshots("shop")
                    ready.checkpoints
                    ready.createSchemas()
                    covering.life()
                }
                HikariDataSource(
                    HikariConfig().apply {
                        jdbcUrl = pool.jdbcUrl
                        username = pool.username
                        password = pool.password
                        connectionInitSql = "SET synchronous_commit = off"
                        maximumPoolSize = 1
                    },
                ).use { off ->
                    val covering = store(off, Ddl.NONE).covering("shop")
                    assertThrows<AsynchronousCommitException> { covering.life() }
                    assertThrows<AsynchronousCommitException> { covering.saveAll(life, GROUP, listOf(at(0, 3))) }
                }
                ready.checkpoints.loadCheckpoint(GROUP, SUBSCRIPTION, 0).assert().isNull()
                // The life is no fact of its own: the connections that wait find it as it was, and save in it.
                ready.covering("shop").saveAll(life, GROUP, listOf(at(0, 3))).assert().isTrue()
            }
        }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a missing table is created by auto alone, and refused by the others`(ddl: Ddl): Unit =
        PostgresFixture.isolated("life_missing").use { pool ->
            val life = PostgresDatabaseLife(pool, ddl = ddl)
            if (ddl == Ddl.AUTO) {
                life.createSchema()
            } else {
                assertThrows<IllegalStateException> { life.createSchema() }.message.assert()
                    .contains("${PostgresDatabaseLife.TABLE} does not exist")
            }
        }

    @Test
    fun `under none the refusal of a missing table is mended by the statement it names`(): Unit =
        PostgresFixture.isolated("life_named").use { pool ->
            val life = PostgresDatabaseLife(pool, ddl = Ddl.NONE)
            val refused = assertThrows<IllegalStateException> { life.createSchema() }.message!!
            execute(pool, refused.substringAfter("Create it:"))
            life.createSchema()
            runBlocking { life.life() }.assert().isNotEmpty()
        }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a logged table, whose row would outlive a crash, is refused until it is unlogged`(ddl: Ddl): Unit =
        PostgresFixture.isolated("life_logged").use { pool ->
            PostgresDatabaseLife(pool).createSchema()
            execute(pool, "ALTER TABLE ${PostgresDatabaseLife.TABLE} SET LOGGED")
            val life = PostgresDatabaseLife(pool, ddl = ddl)
            val refused = assertThrows<IllegalStateException> { life.createSchema() }.message!!
            refused.assert().contains("is not an UNLOGGED table")
            execute(pool, refused.substringAfter("Make it one: "))
            life.createSchema()
        }

    @ParameterizedTest
    @CsvSource(
        "AUTO, SELECT",
        "AUTO, INSERT",
        "VALIDATE, SELECT",
        "VALIDATE, INSERT",
        "NONE, SELECT",
        "NONE, INSERT",
    )
    fun `a table the store's role may not read or write is refused until it is granted`(ddl: Ddl, privilege: String) {
        PostgresFixture.isolated("life_grants").use { owner ->
            PostgresDatabaseLife(owner).createSchema()
            roleWithout(owner, privilege) { role, pool ->
                val life = PostgresDatabaseLife(pool, ddl = ddl)
                val refused = assertThrows<IllegalStateException> { life.createSchema() }.message!!
                refused.assert().contains("may not read and write ${PostgresDatabaseLife.TABLE}")
                execute(owner, refused.substringAfter("Grant it: ").replace("<role>", role))
                life.createSchema()
                runBlocking { life.life() }.assert().isNotEmpty()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a store that covers no context starts without the table, one that does is asked for it`(ddl: Ddl): Unit =
        PostgresFixture.isolated("life_uncovered").use { pool ->
            store(pool, ddl).let { store ->
                store.snapshots("shop")
                store.createSchemas()
            }
            exists(pool).assert().isFalse()

            // Covered once its snapshots are open, as well as before: the schema step finds it so.
            val covered = store(pool, ddl)
            covered.snapshots("shop")
            covered.covering("shop")
            if (ddl == Ddl.AUTO) {
                covered.createSchemas()
                exists(pool).assert().isTrue()
            } else {
                assertThrows<IllegalStateException> { covered.createSchemas() }.message.assert()
                    .contains(PostgresDatabaseLife.TABLE)
            }
        }

    private fun store(pool: DataSource, ddl: Ddl = Ddl.AUTO) =
        PostgresStore(StoreConfig("life", PostgresStoreProvider.TYPE, ddl = ddl), pool)

    private fun PostgresStore.covering(context: String): CoveringCheckpoints =
        checkNotNull(facet(CoveredSnapshots::class.java)).cover(context)

    private fun at(partition: Int, position: Long) = Checkpoint.of(SUBSCRIPTION, partition, position)

    private fun snapshot(id: String) = SnapshotRecord(
        ref = AggregateType("shop", "order").ref("t", id),
        version = 1,
        schemaFingerprint = "fingerprint",
        state = """{"id":"$id"}""",
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-1",
    )

    /** Runs [block] with a role that has every privilege it needs on [owner]'s schema but [privilege] on the life. */
    private fun roleWithout(owner: HikariDataSource, privilege: String, block: (String, DataSource) -> Unit) {
        val role = "wow_life_" + UUID.randomUUID().toString().replace("-", "").take(ROLE_SUFFIX)
        val schema = text(owner, "SELECT current_schema()")
        execute(owner, "CREATE ROLE $role")
        try {
            execute(owner, "GRANT USAGE ON SCHEMA $schema TO $role")
            execute(owner, "GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA $schema TO $role")
            execute(owner, "REVOKE $privilege ON ${PostgresDatabaseLife.TABLE} FROM $role")
            // Connected as the owner, then acting as the role: the suite's other pools may hold every connection slot
            // but the superusers' reserved ones, and the role's privileges are what PostgreSQL checks either way.
            HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = owner.jdbcUrl
                    username = owner.username
                    password = owner.password
                    connectionInitSql = "SET ROLE $role"
                    maximumPoolSize = 1
                },
            ).use { block(role, it) }
        } finally {
            execute(owner, "DROP OWNED BY $role")
            execute(owner, "DROP ROLE $role")
        }
    }

    private companion object {
        const val SUBSCRIPTION = "wow.snapshot"
        val GROUP = CheckpointGroup.of(LeaseGroup.of("svc", "life"))
        const val NODES = 8
        const val ROUNDS = 20
        const val ATTEMPTS = 5
        const val ROLE_SUFFIX = 12

        fun execute(dataSource: DataSource, sql: String) {
            dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
        }

        fun text(dataSource: DataSource, sql: String): String = dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    rows.next()
                    rows.getString(1)
                }
            }
        }

        fun startTime(dataSource: DataSource): String = text(dataSource, "SELECT pg_postmaster_start_time()::text")

        fun exists(dataSource: DataSource): Boolean =
            text(dataSource, "SELECT (to_regclass('${PostgresDatabaseLife.TABLE}') IS NOT NULL)::text") == "true"

        /** How far PostgreSQL has inserted its WAL: past every record committed so far. */
        fun insertedTo(dataSource: DataSource): String =
            text(dataSource, "SELECT pg_current_wal_insert_lsn()::text")

        /** Whether PostgreSQL has not flushed its WAL up to [lsn] yet. */
        fun flushedBefore(dataSource: DataSource, lsn: String): Boolean =
            text(dataSource, "SELECT (pg_current_wal_flush_lsn() < '$lsn'::pg_lsn)::text") == "true"
    }
}
