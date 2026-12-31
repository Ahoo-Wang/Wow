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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.postgres.query.QueryFixtures
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.store.CoveredSnapshots
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.util.UUID
import javax.sql.DataSource

/**
 * A PostgreSQL store refuses writing connections whose `synchronous_commit` is `off` (from the server, the database,
 * the role, or the connection), aborts the refused connection so the pool does not lend it again, allows `local`,
 * warns instead of refusing in development, and leaves read-only query connections and snapshot-only stores unchecked
 * (#10377).
 */
class PostgresSynchronousCommitTest {
    private val container get() = WowContainers.postgres

    @Test
    fun `refuses a log when synchronous_commit is off for the role, under auto and ddl none`() {
        val roleSuffix = suffix()
        val role = "sync_off_role_$roleSuffix"
        val roleSchema = "sync_off_rschema_$roleSuffix"
        execAdmin(
            "CREATE ROLE $role LOGIN PASSWORD 'secret'",
            "ALTER ROLE $role SET synchronous_commit = off",
            "CREATE SCHEMA AUTHORIZATION $role",
            "CREATE SCHEMA $roleSchema AUTHORIZATION $role",
        )
        try {
            val roleContext = PostgresFixture.newContext("role-off")
            // Pre-create schema as admin so ddl: none has existing tables to open against.
            val noneContext = PostgresFixture.newContext("role-off-none")
            poolForSchema(roleSchema).use { adminPool ->
                PostgresEventLog(adminPool, noneContext, 2).also {
                    it.createSchema()
                    it.createTable("order")
                }
                adminPool.connection.use { conn ->
                    conn.createStatement().use {
                        it.execute("GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA $roleSchema TO $role")
                    }
                }
            }
            poolForSchema(roleSchema, user = role, pass = "secret").use { rolePool ->
                assertLogRefused(rolePool, roleContext, Ddl.AUTO, expectedSource = "Set by the role;")
                assertLogRefused(rolePool, noneContext, Ddl.VALIDATE, expectedSource = "Set by the role;")
                assertLogRefused(rolePool, noneContext, Ddl.NONE, expectedSource = "Set by the role;")
            }
        } finally {
            execAdmin(
                "DROP SCHEMA IF EXISTS $roleSchema CASCADE",
                "DROP SCHEMA IF EXISTS $role CASCADE",
                "DROP ROLE IF EXISTS $role",
            )
        }
    }

    @Test
    fun `refuses a log when synchronous_commit is off for the database, under auto and ddl none`() {
        val db = "sync_off_db_${suffix()}"
        execAdmin("CREATE DATABASE $db")
        try {
            execAdmin("ALTER DATABASE $db SET synchronous_commit = off")
            val dbUrl = container.jdbcUrl.replace("/${container.databaseName}", "/$db")
            // Pre-create schema with session override so ddl: none can be exercised on the off database.
            val dbNoneContext = PostgresFixture.newContext("db-off-none")
            pool(dbUrl, initSql = "SET synchronous_commit = on").use { setupPool ->
                PostgresEventLog(setupPool, dbNoneContext, 2).also {
                    it.createSchema()
                    it.createTable("order")
                }
            }
            pool(dbUrl).use { dbPool ->
                assertLogRefused(
                    dbPool,
                    PostgresFixture.newContext("db-off"),
                    Ddl.AUTO,
                    expectedSource = "Set by the database;",
                )
                assertLogRefused(dbPool, dbNoneContext, Ddl.VALIDATE, expectedSource = "Set by the database;")
                assertLogRefused(dbPool, dbNoneContext, Ddl.NONE, expectedSource = "Set by the database;")
            }
        } finally {
            execAdmin(
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '$db' AND pid <> pg_backend_pid()",
                "DROP DATABASE IF EXISTS $db",
            )
        }
    }

    @Test
    fun `refuses a log when synchronous_commit is off from pool init SQL or URL options, under auto and ddl none`() {
        val poolSchema = "sync_off_pool_${suffix()}"
        execAdmin("CREATE SCHEMA $poolSchema")
        try {
            val poolNoneContext = PostgresFixture.newContext("pool-off-none")
            poolForSchema(poolSchema).use { setupPool ->
                PostgresEventLog(setupPool, poolNoneContext, 2).also {
                    it.createSchema()
                    it.createTable("order")
                }
            }
            poolForSchema(poolSchema, initSql = "SET synchronous_commit = off").use { initOffPool ->
                assertLogRefused(
                    initOffPool,
                    PostgresFixture.newContext("pool-off"),
                    Ddl.AUTO,
                    expectedSource = "Set by a SET on the connection;",
                )
                assertLogRefused(
                    initOffPool,
                    poolNoneContext,
                    Ddl.VALIDATE,
                    expectedSource = "Set by a SET on the connection;",
                )
                assertLogRefused(
                    initOffPool,
                    poolNoneContext,
                    Ddl.NONE,
                    expectedSource = "Set by a SET on the connection;",
                )
            }

            // JDBC URL options setting synchronous_commit = off (pg_settings source = client)
            val urlWithOptions = container.jdbcUrl + (if ('?' in container.jdbcUrl) "&" else "?") +
                "currentSchema=$poolSchema&options=-c%20synchronous_commit=off"
            pool(urlWithOptions).use { optionsOffPool ->
                assertLogRefused(
                    optionsOffPool,
                    PostgresFixture.newContext("options-off"),
                    Ddl.AUTO,
                    expectedSource = "Set by the connection's start;",
                )
                assertLogRefused(
                    optionsOffPool,
                    poolNoneContext,
                    Ddl.VALIDATE,
                    expectedSource = "Set by the connection's start;",
                )
                assertLogRefused(
                    optionsOffPool,
                    poolNoneContext,
                    Ddl.NONE,
                    expectedSource = "Set by the connection's start;",
                )
            }
        } finally {
            execAdmin("DROP SCHEMA IF EXISTS $poolSchema CASCADE")
        }
    }

    @Test
    fun `refuses a running log once its role is switched to off and recovers after reset`() {
        val roleSuffix = suffix()
        val role = "sync_switch_role_$roleSuffix"
        val schema = "sync_switch_schema_$roleSuffix"
        execAdmin(
            "CREATE ROLE $role LOGIN PASSWORD 'secret'",
            "CREATE SCHEMA $schema AUTHORIZATION $role",
        )
        try {
            val context = PostgresFixture.newContext("switch")
            val type = AggregateType(context, "order")
            poolForSchema(schema, user = role, pass = "secret", maxPoolSize = 1).use { rolePool ->
                val store = PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), rolePool)
                val log = store.log(context, 2)
                store.createSchemas()
                runBlocking { log.append(stream(type, "before")) }
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)

                // Switch role to off and evict the pool so the next borrow opens a new physical connection.
                execAdmin("ALTER ROLE $role SET synchronous_commit = off")
                rolePool.hikariPoolMXBean.softEvictConnections()

                val refused = runBlocking { log.append(stream(type, "while-off")) }
                    .unwritten<AsynchronousCommitException>()
                refused.message.assert().contains("synchronous_commit", "Set by the role;")

                // Reset role back to default and verify appends succeed again with nothing lost or written while off.
                execAdmin("ALTER ROLE $role RESET synchronous_commit")
                runBlocking { log.append(stream(type, "after")) }
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                runBlocking { log.positionOf(type.ref("t1", "while-off"), 1) }.assert().isNull()
            }
        } finally {
            execAdmin(
                "DROP SCHEMA IF EXISTS $schema CASCADE",
                "DROP ROLE IF EXISTS $role",
            )
        }
    }

    @Test
    fun `refuses a log when synchronous_commit is off on the server`() {
        PostgreSQLContainer(WowContainers.POSTGRES_IMAGE)
            .withCommand("postgres", "-c", "synchronous_commit=off")
            .use { serverOff ->
                serverOff.start()
                pool(serverOff.jdbcUrl, user = serverOff.username, pass = serverOff.password).use { ds ->
                    assertLogRefused(ds, "server-off", Ddl.AUTO, expectedSource = "Set by the server (")
                }
            }
    }

    @Test
    fun `aborts a refused connection so the pool does not lend it again`() {
        val schema = "sync_abort_${suffix()}"
        execAdmin("CREATE SCHEMA $schema")
        try {
            val context = PostgresFixture.newContext("abort")
            // Pre-create log tables with a separate pool so the single-connection pool starts completely unprobed.
            poolForSchema(schema).use { setup ->
                PostgresEventLog(setup, context, 2).also {
                    it.createSchema()
                    it.createTable("order")
                }
            }
            poolForSchema(schema, maxPoolSize = 1).use { singlePool ->
                // Poison the single pooled connection with session-level synchronous_commit = off before Wow sees it.
                val poisonedPid = singlePool.connection.use { conn ->
                    conn.createStatement().use { st ->
                        st.execute("SET synchronous_commit = off")
                        st.executeQuery("SELECT pg_backend_pid()").use { rs ->
                            rs.next()
                            rs.getInt(1)
                        }
                    }
                }
                val config = StoreConfig.of("main", PostgresStoreProvider.TYPE, ddl = Ddl.NONE)
                val store = PostgresStore(config, singlePool)
                val log = store.log(context, 2)
                val refused = runBlocking { log.append(stream(AggregateType(context, "order"), "a-1")) }
                    .unwritten<AsynchronousCommitException>()
                refused.message.assert().contains("synchronous_commit", "Set by a SET on the connection;")

                // The pool must have discarded the aborted connection and opened a fresh backend.
                val freshPid = singlePool.connection.use { conn ->
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT pg_backend_pid(), current_setting('synchronous_commit')").use { rs ->
                            rs.next()
                            rs.getString(2).assert().isNotEqualTo("off")
                            rs.getInt(1)
                        }
                    }
                }
                freshPid.assert().isNotEqualTo(poisonedPid)

                // Subsequent write on the fresh connection succeeds.
                runBlocking { log.append(stream(AggregateType(context, "order"), "a-1")) }
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
        } finally {
            execAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    @Test
    fun `allows synchronous_commit local and warns instead of refusing in development`() {
        val schema = "sync_local_dev_${suffix()}"
        execAdmin("CREATE SCHEMA $schema")
        try {
            // synchronous_commit = local is allowed outside development.
            poolForSchema(schema, initSql = "SET synchronous_commit = local").use { localPool ->
                val context = PostgresFixture.newContext("local-ok")
                val store = PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), localPool)
                val log = store.log(context, 2)
                store.createSchemas()
                runBlocking { log.append(stream(AggregateType(context, "order"), "l-1")) }
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }

            // development = true with synchronous_commit = off warns and starts.
            val logger = LoggerFactory.getLogger("me.ahoo.wow.postgres") as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                poolForSchema(schema, initSql = "SET synchronous_commit = off").use { devPool ->
                    val context = PostgresFixture.newContext("dev-warn")
                    val store = PostgresStore(
                        StoreConfig.of("dev", PostgresStoreProvider.TYPE, development = true),
                        devPool,
                    )
                    val log = store.log(context, 2)
                    store.createSchemas()
                    runBlocking { log.append(stream(AggregateType(context, "order"), "d-1")) }
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                }
                appender.list.filter { it.level == Level.WARN && "synchronous_commit" in it.formattedMessage }
                    .assert().isNotEmpty()
            } finally {
                logger.detachAppender(appender)
                appender.stop()
            }
        } finally {
            execAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    @Test
    fun `does not refuse read-only queries, snapshot-only stores, or covered snapshot saves`() {
        val schema = "sync_exempt_${suffix()}"
        execAdmin("CREATE SCHEMA $schema")
        try {
            val context = PostgresFixture.newContext("exempt")
            val type = AggregateType(context, "order")

            // 1. Snapshot-only store with synchronous_commit = off is not refused.
            poolForSchema(schema, initSql = "SET synchronous_commit = off").use { offPool ->
                val snapshotOnly = PostgresStore(StoreConfig.of("snaps", PostgresStoreProvider.TYPE), offPool)
                val snapshots = snapshotOnly.snapshots(context)
                snapshotOnly.createSchemas()
                runBlocking {
                    snapshots.save(snapshot(type, "s-1")).written.assert().isTrue()
                    snapshots.load(type.ref("t1", "s-1"))?.version.assert().isEqualTo(1)
                }
            }

            // 2. Read-only query connections with synchronous_commit = off are not refused.
            poolForSchema(schema).use { writePool ->
                poolForSchema(schema, initSql = "SET synchronous_commit = off").use { queryOffPool ->
                    val store = PostgresStore(
                        StoreConfig.of("main", PostgresStoreProvider.TYPE),
                        writePool,
                        queryDataSource = queryOffPool,
                    )
                    val queries = checkNotNull(store.facet(StoreQueries::class.java))
                    val snapshotsQueries = checkNotNull(queries.snapshots(StoreQueryOptions.DEFAULT))
                    val binding = checkNotNull(snapshotsQueries.binding(type))
                    runBlocking {
                        val querySchema = QueryFixtures.schema(type, binding.storage)
                        binding.backend.count(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), querySchema))
                            .assert().isEqualTo(1L)
                    }
                }
            }

            // 3. Covered snapshot batches still lower synchronous_commit = off for their own transaction only.
            poolForSchema(schema, maxPoolSize = 1).use { singlePool ->
                val coveredContext = PostgresFixture.newContext("covered")
                val coveredType = AggregateType(coveredContext, "order")
                val store = PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), singlePool)
                val log = store.log(coveredContext, 2)
                val snapshots = store.snapshots(coveredContext)
                checkNotNull(store.facet(CoveredSnapshots::class.java)).cover(coveredContext)
                store.createSchemas()
                runBlocking {
                    snapshots.saveAll(listOf(snapshot(coveredType, "c-1")))
                        .assert().containsExactly(SnapshotSaveOutcome.Written)
                    log.append(stream(coveredType, "c-1"))
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                }
            }
        } finally {
            execAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    private fun assertLogRefused(dataSource: DataSource, context: String, ddl: Ddl, expectedSource: String) {
        val store = PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE, ddl = ddl), dataSource)
        val log = store.log(context, 2)
        val startFailure = assertThrows<AsynchronousCommitException> { store.createSchemas() }
        startFailure.assert().isInstanceOf(StorageUnavailableException::class.java)
        startFailure.message.assert()
            .contains("synchronous_commit", expectedSource)
        // The refusal repeats on every append, alone and in a group: it sent nothing, so each stream is unwritable.
        val type = AggregateType(context, "order")
        val alone = runBlocking { log.append(stream(type, "x-1")) }
        val group = runBlocking { log.appendAll(listOf("x-2", "x-3").map { Append.of(stream(type, it)) }) }
        group.assert().hasSize(2)
        (group + alone).forEach {
            it.unwritten<AsynchronousCommitException>().message.assert()
                .contains("synchronous_commit", expectedSource)
        }
    }

    private fun execAdmin(vararg sqls: String) {
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { conn ->
            conn.createStatement().use { st ->
                sqls.forEach { st.execute(it) }
            }
        }
    }

    private fun poolForSchema(
        schema: String,
        user: String = container.username,
        pass: String = container.password,
        initSql: String? = null,
        maxPoolSize: Int = 2,
    ): HikariDataSource {
        val url = container.jdbcUrl + (if ('?' in container.jdbcUrl) "&" else "?") + "currentSchema=$schema"
        return pool(url, user, pass, initSql, maxPoolSize)
    }

    private fun pool(
        url: String,
        user: String = container.username,
        pass: String = container.password,
        initSql: String? = null,
        maxPoolSize: Int = 2,
    ): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = url
            username = user
            password = pass
            maximumPoolSize = maxPoolSize
            minimumIdle = 0
            connectionInitSql = initSql
        },
    )

    private fun stream(type: AggregateType, id: String): EventStreamRecord = EventStreamRecord(
        ref = type.ref("t1", id),
        version = 1,
        requestId = "req-$id",
        commandId = "cmd-$id",
        commandType = "${type.context}.${type.name}.Create",
        events = listOf(EventRecord("${type.context}.${type.name}.Created", 1, "{}")),
        commitTime = 1_000L,
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    private fun snapshot(type: AggregateType, id: String): SnapshotRecord = SnapshotRecord(
        ref = type.ref("t1", id),
        version = 1,
        schemaFingerprint = "fp",
        state = """{"id":"$id"}""",
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-1",
    )

    private fun suffix(): String = UUID.randomUUID().toString().replace("-", "").take(10)
}
