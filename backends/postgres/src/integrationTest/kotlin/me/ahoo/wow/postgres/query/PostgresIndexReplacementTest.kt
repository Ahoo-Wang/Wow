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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.store.QueryIndexBuild
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #8435 on PostgreSQL, read from the catalog alone: a changed definition never leaves the table without the index it
 * replaces while it builds; a build that finished without its node is not built again; a build another session runs is
 * not waited for; and no build holds back another node's start, first snapshot write or first append to its table.
 */
class PostgresIndexReplacementTest {
    private val type = AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")
    private val table = PostgresSnapshotTables(type.context, type.name).snapshot

    private fun indexes(): StoreQueryIndexes {
        val store = PostgresStore(StoreConfig("replacement", PostgresStoreProvider.TYPE), PostgresFixture.dataSource)
        return checkNotNull(checkNotNull(store.facet<StoreQueries>()).snapshots(StoreQueryOptions.DEFAULT)?.indexes)
            .also { it.prepare(type) }
    }

    private fun plan(vararg keys: String): QueryIndexPlan = QueryIndexPlan.of(
        runBlocking { QueryFixtures.schema(type, PostgresSnapshotStorageAdapter) },
        listOf(QueryIndexDeclaration("ix_replaced", keys.toList())),
    )

    @Test
    fun `a changed definition should leave the index it replaces valid while it builds`(): Unit = runBlocking {
        indexes().manage(type, plan("state.status"))
        validWith("status").assert().isEqualTo(1)
        val holder = hold()
        val building = async(Dispatchers.IO) { indexes().manage(type, plan("state.createdAt")) }
        try {
            waitForConcurrentIndexStep()
            // The index the running nodes plan with still serves them.
            validWith("status").assert().isEqualTo(1)
        } finally {
            holder.close()
        }
        building.await()
        validWith("createdAt").assert().isEqualTo(1)
    }

    @Test
    fun `a build that finished without its node should not be built again`() {
        val indexes = indexes()
        indexes.manage(type, plan("state.status"))
        val built = indexWith("status")
        // What a node killed between its build and anything after it leaves: the build, and nothing more.
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("COMMENT ON INDEX ${built.second} IS NULL") }
        }
        indexes.manage(type, plan("state.status"))
        indexWith("status").first.assert().isEqualTo(built.first)
    }

    @Test
    fun `a build another session runs should not be waited for`(): Unit = runBlocking {
        val indexes = indexes()
        val holder = hold()
        val building = async(Dispatchers.IO) { indexes.manage(type, plan("state.status")) }
        try {
            waitForConcurrentIndexStep()
            atOnce { indexes().manage(type, plan("state.status")) }
        } finally {
            holder.close()
        }
        building.await()
        validWith("status").assert().isEqualTo(1)
    }

    @Test
    fun `a node's start and first snapshot write should not wait for a build on the table`(): Unit = runBlocking {
        val indexes = indexes()
        val holder = hold()
        val building = async(Dispatchers.IO) { indexes.manage(type, plan("state.status")) }
        try {
            waitForConcurrentIndexStep()
            atOnce {
                // Another node's store: its start makes sure of the table, then it writes a snapshot.
                val store = PostgresSnapshotStore(PostgresFixture.dataSource, type.context)
                store.createTable(type.name)
                store.save(
                    SnapshotRecord(
                        ref = type.ref("tenant", "first"),
                        version = 1,
                        schemaFingerprint = "fingerprint",
                        state = """{"status":"NEW"}""",
                        firstEventTime = 1_000L,
                        lastEventTime = 1_000L,
                        appendId = "append-1",
                    ),
                ).written.assert().isTrue()
            }
        } finally {
            holder.close()
        }
        building.await()
    }

    @Test
    fun `a node's first append should not wait for a build on its log table`(): Unit = runBlocking {
        PostgresFixture.log(PARTITIONS, type.context, listOf(type.name))
        val log = PostgresQueryIndexes.logTable(type.context, type.name)
        val name = QueryIndexNames.managed("wow_log", "by_tenant", "$log (tenant_id)", "by_tenant")
        val index =
            PostgresQueryIndex(name, log, "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"$name\" ON $log (tenant_id)")
        val holder = hold(log)
        val building = async(Dispatchers.IO) {
            PostgresQueryIndexes.manage(PostgresFixture.dataSource, Ddl.AUTO, log, listOf(index))
        }
        try {
            waitForConcurrentIndexStep()
            atOnce {
                // Another node's log: its start makes sure of the log's tables, then it appends a first stream.
                val other = PostgresEventLog(
                    PostgresFixture.dataSource,
                    type.context,
                    PARTITIONS
                ).also { it.createSchema() }
                other.append(
                    EventStreamRecord(
                        ref = type.ref("tenant", "first"),
                        version = 1,
                        commandId = "c-first",
                        requestId = "r-first",
                        commandType = "${type.context}.order.Create",
                        commitTime = 1_000L,
                        events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
                        scope = Scope.NONE,
                        appendId = "append-first",
                    ),
                )
            }
        } finally {
            holder.close()
        }
        building.await().created.assert().containsExactly(name)
    }

    @Test
    fun `a planned index whose table another session's build lock holds should be answered as building`() {
        val indexes = indexes()
        val name = indexes.inspect(type, plan("state.status")).missing.single()
        // Another node's build lock, held between two of its steps: no build of it shows yet.
        PostgresFixture.dataSource.connection.use { holder ->
            holder.prepareStatement(
                "SELECT pg_advisory_lock((?::bigint << 32) | to_regclass(?)::oid::bigint), pg_backend_pid()",
            ).use { lock ->
                lock.setInt(1, PostgresQueryIndexes.BUILD_LOCK_CLASS)
                lock.setString(2, table)
                lock.executeQuery().use { rows ->
                    rows.next()
                    val report = indexes.manage(type, plan("state.status"))
                    report.created.assert().isEmpty()
                    report.building.assert()
                        .containsExactly(QueryIndexBuild(name, "pid ${rows.getInt(2)}", null, null, null))
                }
            }
        }
        indexes.manage(type, plan("state.status")).created.assert().containsExactly(name)
    }

    @Test
    fun `a build should not be cancelled by the role's statement_timeout, however long it waits`(): Unit =
        runBlocking {
            // A pool whose sessions run under a statement_timeout, as a role's or a database's setting gives them.
            val config = HikariConfig().apply {
                jdbcUrl = WowContainers.postgres.jdbcUrl
                username = WowContainers.postgres.username
                password = WowContainers.postgres.password
                maximumPoolSize = 2
                connectionInitSql = "SET statement_timeout = '1s'"
            }
            HikariDataSource(config).use { pool ->
                val store = PostgresStore(StoreConfig("timeouts", PostgresStoreProvider.TYPE), pool)
                val indexes = checkNotNull(
                    checkNotNull(store.facet<StoreQueries>()).snapshots(StoreQueryOptions.DEFAULT)?.indexes,
                )
                indexes.prepare(type)
                val holder = hold()
                val building = async(Dispatchers.IO) { indexes.manage(type, plan("state.status")) }
                try {
                    waitForConcurrentIndexStep()
                    // Past the session's statement_timeout, behind a transaction the build waits for.
                    delay(STATEMENT_TIMEOUT_PAST)
                } finally {
                    holder.close()
                }
                building.await().created.assert().hasSize(1)
                // The session keeps its own setting after the build.
                pool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SHOW statement_timeout").use { rows ->
                            rows.next()
                            rows.getString(1).assert().isEqualTo("1s")
                        }
                    }
                }
            }
        }

    @Test
    fun `inspecting the indexes of a table not made yet should make nothing`() {
        val store = PostgresStore(StoreConfig("inspect", PostgresStoreProvider.TYPE), PostgresFixture.dataSource)
        val indexes = checkNotNull(
            checkNotNull(store.facet<StoreQueries>()).snapshots(StoreQueryOptions.DEFAULT)?.indexes,
        )
        val plan = plan("state.status")
        indexes.inspect(type, plan).missing.assert().hasSize(1)
        indexes.dropUnplanned(type, plan).assert().isEmpty()
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT to_regclass(?) IS NULL").use { query ->
                query.setString(1, table)
                query.executeQuery().use { rows ->
                    rows.next()
                    rows.getBoolean(1).assert().isTrue()
                }
            }
        }
    }

    /**
     * [block], answered within [ANSWER_BOUND] on a thread of its own, or a [java.util.concurrent.TimeoutException]: a
     * call that waited for a build would answer only once the build ended, which the test holds back meanwhile.
     */
    private fun <T> atOnce(block: suspend () -> T): T =
        CompletableFuture.supplyAsync { runBlocking { block() } }.get(
            ANSWER_BOUND.inWholeMilliseconds,
            TimeUnit.MILLISECONDS
        )

    /** A writer's transaction on [table], open until closed: a concurrent index step waits for it. */
    private fun hold(table: String = this.table): AutoCloseable {
        val connection = PostgresFixture.dataSource.connection
        connection.autoCommit = false
        connection.createStatement().use { it.execute("LOCK TABLE $table IN ROW EXCLUSIVE MODE") }
        return AutoCloseable { connection.use { it.rollback() } }
    }

    /** Waits until a concurrent index step on the table waits for a lock: a build's, or a drop's. */
    private suspend fun waitForConcurrentIndexStep() = withTimeout(ANSWER_BOUND) {
        while (!concurrentIndexStepWaits()) delay(POLL)
    }

    private fun concurrentIndexStepWaits(): Boolean = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT 1 FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%INDEX CONCURRENTLY%' " +
                "AND query LIKE ?",
        ).use { query ->
            query.setString(1, "%${type.context}%")
            query.executeQuery().use { it.next() }
        }
    }

    /** The valid indexes of the table whose definition reads [path]. */
    private fun validWith(path: String): Int = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM pg_index WHERE indrelid = to_regclass(?) AND indisvalid " +
                "AND pg_get_indexdef(indexrelid) LIKE ?",
        ).use { query ->
            query.setString(1, table)
            query.setString(2, "%$path%")
            query.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    /** The identity and the quoted name of the one index of the table whose definition reads [path]. */
    private fun indexWith(path: String): Pair<Long, String> = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT indexrelid::oid, quote_ident(indexrelid::regclass::text) FROM pg_index " +
                "WHERE indrelid = to_regclass(?) AND pg_get_indexdef(indexrelid) LIKE ?",
        ).use { query ->
            query.setString(1, table)
            query.setString(2, "%$path%")
            query.executeQuery().use { rows ->
                rows.next().assert().isTrue()
                (rows.getLong(1) to rows.getString(2)).also { rows.next().assert().isFalse() }
            }
        }
    }

    private companion object {
        const val PARTITIONS = 4
        val STATEMENT_TIMEOUT_PAST = 1_500.milliseconds
        val POLL = 20.milliseconds

        /** Within one lock wait of a schema step: an answer that waited for a build would take longer. */
        val ANSWER_BOUND = 4.seconds
    }
}
