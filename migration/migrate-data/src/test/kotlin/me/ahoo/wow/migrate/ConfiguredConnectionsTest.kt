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

package me.ahoo.wow.migrate

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoDatabase
import com.zaxxer.hikari.HikariDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URLClassLoader
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

/**
 * The connections a configuration names, built without connecting: a PostgreSQL target behind a pool of its
 * `poolSize`, opened on first use and closed with the connections.
 */
class ConfiguredConnectionsTest {
    private fun config() = MigrationConfig(
        map = "migration-map.json",
        manifests = emptyList(),
        source = SourceConfig("mongodb://localhost:27017", "example_db"),
        target = TargetConfig(
            "postgres",
            jdbcUrl = "jdbc:postgresql://localhost:5432/wow",
            username = "wow",
            poolSize = 3
        ),
    )

    @Test
    fun `a PostgreSQL target is pooled as configured, and the pool closes with the connections`(): Unit = runBlocking {
        val connections = ConfiguredConnections(config())
        val store = connections.snapshotStoreOf("example") as PostgresSnapshotStore
        val pool = store.javaClass.declaredFields.single { it.type == javax.sql.DataSource::class.java }
            .apply { isAccessible = true }.get(store) as HikariDataSource
        pool.maximumPoolSize.assert().isEqualTo(3)
        pool.username.assert().isEqualTo("wow")
        connections.close()
        pool.isClosed.assert().isTrue()
    }

    /** The name of the database [store] reads, held as its one `MongoDatabase`. */
    private fun databaseOf(store: Any): String = store.javaClass.declaredFields
        .single { MongoDatabase::class.java.isAssignableFrom(it.type) }
        .apply { isAccessible = true }.get(store).let { (it as MongoDatabase).name }

    @Test
    fun `every value written env NAME should be read from the environment, and only the value read used`(): Unit = runBlocking {
        val environment = mapOf(
            "SOURCE_URI" to "mongodb://localhost:27017",
            "SOURCE_DB" to "example_db",
            "PG_URL" to "jdbc:postgresql://localhost:5432/wow",
            "PG_USER" to "wow",
            "PG_PASSWORD" to "secret",
        )
        val written = config().copy(
            source = SourceConfig("env:SOURCE_URI", "env:SOURCE_DB"),
            target = TargetConfig(
                TargetConfig.POSTGRES,
                jdbcUrl = "env:PG_URL",
                username = "env:PG_USER",
                password = "env:PG_PASSWORD",
            ),
        )
        val connections = ConfiguredConnections(written) { environment[it] }
        connections.source.store.assert().isEqualTo("the MongoDB database example_db")
        listOf(connections.snapshots, connections.reservations, connections.nineXTarget).forEach {
            databaseOf(it).assert().isEqualTo("example_db")
        }
        val store = connections.snapshotStoreOf("example") as PostgresSnapshotStore
        val pool = store.javaClass.declaredFields.single { it.type == javax.sql.DataSource::class.java }
            .apply { isAccessible = true }.get(store) as HikariDataSource
        pool.jdbcUrl.assert().isEqualTo("jdbc:postgresql://localhost:5432/wow")
        pool.username.assert().isEqualTo("wow")
        pool.password.assert().isEqualTo("secret")
        connections.close()

        // A MongoDB target's client is made from its URI as read: `env:TARGET_URI` itself is no connection string.
        val mongo = mapOf("TARGET_URI" to "mongodb://localhost:27017", "TARGET_DB" to "wow") + environment
        val target = TargetConfig(TargetConfig.MONGO, uri = "env:TARGET_URI", database = "env:TARGET_DB")
        ConfiguredConnections(written.copy(target = target)) { mongo[it] }.close()
    }

    @Test
    fun `an unused pool is never opened`() {
        val connections = ConfiguredConnections(config())
        connections.close()
    }

    @Test
    fun `partial init failure when opening targetClient closes already-opened sourceClient`() {
        val sourceClient = mockk<MongoClient>(relaxed = true)
        val boom = IllegalArgumentException("bad target uri")
        val mongoTargetConfig = config().copy(
            target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://bad-target", database = "wow"),
        )
        val thrown = assertThrows<IllegalArgumentException> {
            ConfiguredConnections(
                mongoTargetConfig,
                mongoClient = { uri ->
                    if (uri == "mongodb://bad-target") throw boom else sourceClient
                },
            )
        }
        thrown.assert().isSameAs(boom)
        verify(exactly = 1) { sourceClient.close() }
    }

    @Test
    fun `partial init failure when opening compensationClient closes targetClient and sourceClient in reverse`() {
        val closed = mutableListOf<String>()
        val sourceClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers { closed += "source" }
        }
        val targetClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers { closed += "target" }
        }
        val boom = IllegalArgumentException("bad compensation uri")
        val cfg = config().copy(
            target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://target", database = "wow"),
            compensation = CompensationConfig("comp_db", "svc", uri = "mongodb://bad-comp"),
        )
        val thrown = assertThrows<IllegalArgumentException> {
            ConfiguredConnections(
                cfg,
                mongoClient = { uri ->
                    when (uri) {
                        "mongodb://target" -> targetClient
                        "mongodb://bad-comp" -> throw boom
                        else -> sourceClient
                    }
                },
            )
        }
        thrown.assert().isSameAs(boom)
        closed.assert().containsExactly("target", "source")
    }

    @Test
    fun `partial init failure when source getDatabase fails closes all opened clients in reverse and suppresses close errors (#9304)`() {
        val closed = mutableListOf<String>()
        val primary = IllegalArgumentException("Database name cannot contain '.'")
        val targetCloseFailure = IllegalStateException("target close failed")
        val sourceClient = mockk<MongoClient>(relaxed = true) {
            every { getDatabase("bad.db") } throws primary
            every { close() } answers { closed += "source" }
        }
        val targetClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers {
                closed += "target"
                throw targetCloseFailure
            }
        }
        val compClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers { closed += "compensation" }
        }
        val cfg = config().copy(
            source = SourceConfig("mongodb://source", "env:SOURCE_DB"),
            target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://target", database = "wow"),
            compensation = CompensationConfig("comp_db", "svc", uri = "mongodb://comp"),
        )

        val thrown = assertThrows<IllegalArgumentException> {
            ConfiguredConnections(
                cfg,
                mongoClient = { uri ->
                    when (uri) {
                        "mongodb://source" -> sourceClient
                        "mongodb://target" -> targetClient
                        "mongodb://comp" -> compClient
                        else -> error("unexpected $uri")
                    }
                },
                environment = { key -> if (key == "SOURCE_DB") "bad.db" else null },
            )
        }

        thrown.assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(targetCloseFailure)
        closed.assert().containsExactly("compensation", "target", "source")
    }

    @Test
    fun `partial init failure when compensation getDatabase fails closes all opened clients across Throwable kinds (#9304)`() {
        val throwables = listOf<Throwable>(
            IllegalArgumentException("bad comp db"),
            AssertionError("fatal comp db error"),
            CancellationException("cancelled comp db"),
        )
        throwables.forEach { primary ->
            val closed = mutableListOf<String>()
            val sourceCloseFailure = IllegalStateException("source close failed")
            val sourceClient = mockk<MongoClient>(relaxed = true) {
                every { getDatabase("example_db") } returns mockk(relaxed = true)
                every { close() } answers {
                    closed += "source"
                    throw sourceCloseFailure
                }
            }
            val targetClient = mockk<MongoClient>(relaxed = true) {
                every { close() } answers { closed += "target" }
            }
            val compClient = mockk<MongoClient>(relaxed = true) {
                every { getDatabase("bad.comp") } throws primary
                every { close() } answers { closed += "compensation" }
            }
            val cfg = config().copy(
                target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://target", database = "wow"),
                compensation = CompensationConfig("bad.comp", "svc", uri = "mongodb://comp"),
            )

            val thrown = assertThrows<Throwable> {
                ConfiguredConnections(
                    cfg,
                    mongoClient = { uri ->
                        when (uri) {
                            "mongodb://target" -> targetClient
                            "mongodb://comp" -> compClient
                            else -> sourceClient
                        }
                    },
                )
            }

            thrown.assert().isSameAs(primary)
            thrown.suppressed.toList().assert().containsExactly(sourceCloseFailure)
            closed.assert().containsExactly("compensation", "target", "source")
        }
    }

    @Test
    fun `partial init failure when shared sourceClient compensation getDatabase fails closes target and source (#9304)`() {
        val closed = mutableListOf<String>()
        val primary = IllegalArgumentException("bad shared comp db")
        val sourceClient = mockk<MongoClient>(relaxed = true) {
            every { getDatabase("example_db") } returns mockk(relaxed = true)
            every { getDatabase("bad.comp") } throws primary
            every { close() } answers { closed += "source" }
        }
        val targetClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers { closed += "target" }
        }
        val cfg = config().copy(
            target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://target", database = "wow"),
            compensation = CompensationConfig("bad.comp", "svc", uri = null),
        )

        val thrown = assertThrows<IllegalArgumentException> {
            ConfiguredConnections(
                cfg,
                mongoClient = { uri -> if (uri == "mongodb://target") targetClient else sourceClient },
            )
        }

        thrown.assert().isSameAs(primary)
        closed.assert().containsExactly("target", "source")
    }

    @Test
    fun `partial init failure when 9x handle construction fails closes all opened clients in reverse (#9304)`() {
        val closed = mutableListOf<String>()
        val primary = IllegalStateException("codec registry failure")
        val badDatabase = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } throws primary
        }
        val sourceClient = mockk<MongoClient>(relaxed = true) {
            every { getDatabase("example_db") } returns badDatabase
            every { close() } answers { closed += "source" }
        }
        val targetClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers { closed += "target" }
        }
        val cfg = config().copy(
            target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://target", database = "wow"),
        )

        val thrown = assertThrows<IllegalStateException> {
            ConfiguredConnections(
                cfg,
                mongoClient = { uri -> if (uri == "mongodb://target") targetClient else sourceClient },
            )
        }

        thrown.assert().isSameAs(primary)
        closed.assert().containsExactly("target", "source")
    }

    @Test
    fun `close closes AutoCloseable leaseStore before dataSource and still closes every client when one fails`(): Unit =
        runBlocking {
            val events = mutableListOf<String>()
            val sourceFailure = IllegalStateException("source close failed")
            val compFailure = IllegalStateException("compensation close failed")
            val sourceClient = mockk<MongoClient>(relaxed = true) {
                every { getDatabase(any()) } returns mockk(relaxed = true)
                every { close() } answers {
                    events += "source"
                    throw sourceFailure
                }
            }
            val compClient = mockk<MongoClient>(relaxed = true) {
                every { getDatabase(any()) } returns mockk(relaxed = true)
                every { close() } answers {
                    events += "compensation"
                    throw compFailure
                }
            }
            var pool: HikariDataSource? = null
            val closeableLease = object : LeaseStore by mockk(relaxed = true), AutoCloseable {
                override fun close() {
                    events += "leaseStore(poolClosed=${pool?.isClosed})"
                }
            }
            val cfg = config().copy(
                compensation = CompensationConfig("comp_db", "svc", uri = "mongodb://comp"),
            )
            val connections = ConfiguredConnections(
                cfg,
                mongoClient = { uri -> if (uri == "mongodb://comp") compClient else sourceClient },
                openPostgresLeaseStore = { ds ->
                    pool = ds as HikariDataSource
                    closeableLease
                },
            )
            connections.leaseStore()
            val thrown = assertThrows<IllegalStateException> { connections.close() }
            thrown.assert().isSameAs(compFailure)
            thrown.suppressed.map { it }.assert().containsExactly(sourceFailure)
            pool!!.isClosed.assert().isTrue()
            events.assert().containsExactly("leaseStore(poolClosed=false)", "compensation", "source")
        }

    @Test
    fun `close isolates failures across targetClient and sourceClient for mongo targets`() {
        val events = mutableListOf<String>()
        val targetFailure = IllegalStateException("target close failed")
        val sourceClient = mockk<MongoClient>(relaxed = true) {
            every { getDatabase(any()) } returns mockk(relaxed = true)
            every { close() } answers { events += "source" }
        }
        val targetClient = mockk<MongoClient>(relaxed = true) {
            every { close() } answers {
                events += "target"
                throw targetFailure
            }
        }
        val cfg = config().copy(
            target = TargetConfig(TargetConfig.MONGO, uri = "mongodb://target", database = "wow"),
        )
        val connections = ConfiguredConnections(
            cfg,
            mongoClient = { uri -> if (uri == "mongodb://target") targetClient else sourceClient },
        )
        val thrown = assertThrows<IllegalStateException> { connections.close() }
        thrown.assert().isSameAs(targetFailure)
        events.assert().containsExactly("target", "source")
    }

    @Test
    fun `classpathManifests closes every created URLClassLoader`() {
        val dir = createTempDirectory("migrate-cp-close")
        val closed = mutableListOf<String>()
        try {
            val manifest = classpathManifests(
                listOf(dir.toString()),
                Thread.currentThread().contextClassLoader,
                loaderOf = { entries, parent ->
                    object : URLClassLoader(arrayOf(Path.of(entries.single()).toUri().toURL()), parent) {
                        override fun close() {
                            closed += entries.single()
                            super.close()
                        }
                    }
                },
            )
            manifest.contexts.assert().isEmpty()
            closed.assert().containsExactly(dir.toString())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `reservationBatchOps opens the backend-specific batch implementation for postgres and mongo targets`(): Unit =
        runBlocking {
            val sessionRows = mockk<java.sql.ResultSet>(relaxed = true) {
                every { next() } returnsMany listOf(true, false)
                every { getString(1) } returns "read committed"
                every { getString(2) } returns "on"
                every { getString(3) } returns null
            }
            val statement = mockk<java.sql.Statement>(relaxed = true) {
                every { executeQuery(any()) } returns sessionRows
            }
            val rows = mockk<java.sql.ResultSet>(relaxed = true) {
                every { next() } returns false
            }
            val prepared = mockk<java.sql.PreparedStatement>(relaxed = true) {
                every { executeQuery() } returns rows
            }
            val connection = mockk<java.sql.Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { createStatement() } returns statement
                every { prepareStatement(any()) } returns prepared
            }
            val pgDataSource = mockk<javax.sql.DataSource> {
                every { this@mockk.connection } returns connection
            }
            ConfiguredConnections(config(), postgresDataSource = { pgDataSource }).use { pg ->
                pg.reservationBatchOps().assert().isInstanceOf(PostgresReservationBatchOps::class.java)
            }
            val database = mockk<MongoDatabase>(relaxed = true) {
                every { withCodecRegistry(any()) } returns this
                every { withWriteConcern(any()) } returns this
                every { withReadPreference(any()) } returns this
                every { withTimeout(any(), any()) } returns this
            }
            val client = mockk<MongoClient>(relaxed = true) {
                every { getDatabase(any()) } returns database
            }
            val mongoCfg = config().copy(
                target = TargetConfig(
                    TargetConfig.MONGO,
                    uri = "mongodb://target",
                    database = "wow",
                    ddl = "none",
                    sharding = "none",
                ),
            )
            ConfiguredConnections(mongoCfg, mongoClient = { client }).use { mongo ->
                mongo.reservationBatchOps().assert().isInstanceOf(MongoReservationBatchOps::class.java)
            }
        }
}
