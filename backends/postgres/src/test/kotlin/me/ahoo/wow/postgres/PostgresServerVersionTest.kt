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
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

class PostgresServerVersionTest {
    private fun captureLogs(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PostgresServerVersion::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
    }

    private fun mockVersionDataSource(version: String?, hasRow: Boolean = true): Pair<DataSource, Statement> {
        val rs = mockk<ResultSet>(relaxed = true) {
            every { next() } returns hasRow
            every { getString(1) } returns version
        }
        val statement = mockk<Statement>(relaxed = true) {
            answersSession()
            every { executeQuery(PostgresServerVersion.VERSION_QUERY) } returns rs
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { createStatement() } returns statement
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        return dataSource to statement
    }

    @Test
    fun `parse handles standard, Debian, prerelease, PostgreSQL prefix, and invalid strings`() {
        PostgresServerVersion.parse("17.0 (Debian 17.0-1.pgdg120+1)")
            .assert().isEqualTo(PostgresServerVersion.Parsed(17, 0))
        PostgresServerVersion.parse("12.0").assert().isEqualTo(PostgresServerVersion.Parsed(12, 0))
        PostgresServerVersion.parse("12beta1").assert().isEqualTo(PostgresServerVersion.Parsed(12, 0))
        PostgresServerVersion.parse("12rc1").assert().isEqualTo(PostgresServerVersion.Parsed(12, 0))
        PostgresServerVersion.parse("11.22 (Ubuntu 11.22-1.pgdg22.04+1)")
            .assert().isEqualTo(PostgresServerVersion.Parsed(11, 22))
        PostgresServerVersion.parse("9.6.24").assert().isEqualTo(PostgresServerVersion.Parsed(9, 6))
        PostgresServerVersion.parse("PostgreSQL 16.4 on x86_64-pc-linux-gnu")
            .assert().isEqualTo(PostgresServerVersion.Parsed(16, 4))

        PostgresServerVersion.parse(null).assert().isNull()
        PostgresServerVersion.parse("").assert().isNull()
        PostgresServerVersion.parse("   ").assert().isNull()
        PostgresServerVersion.parse("unknown").assert().isNull()
        PostgresServerVersion.parse("99999999999999999999.0").assert().isNull()
        PostgresServerVersion.parse("12.99999999999999999999").assert().isNull()
    }

    @Test
    fun `isSupported checks documented minimum PostgreSQL 15`() {
        PostgresServerVersion.isSupported(PostgresServerVersion.Parsed(14, 13)).assert().isFalse()
        PostgresServerVersion.isSupported(PostgresServerVersion.Parsed(12, 0)).assert().isFalse()
        PostgresServerVersion.isSupported(PostgresServerVersion.Parsed(15, 0)).assert().isTrue()
        PostgresServerVersion.isSupported(PostgresServerVersion.Parsed(15, 1)).assert().isTrue()
        PostgresServerVersion.isSupported(PostgresServerVersion.Parsed(17, 0)).assert().isTrue()
    }

    @Test
    fun `check warns below minimum, logs debug at or above minimum, and degrades gracefully on errors`() {
        val belowEvents = captureLogs {
            PostgresServerVersion.check("primary") { "14.13 (Debian 14.13-1)" }
        }
        val warnings = belowEvents.filter { it.level == Level.WARN }
        warnings.size.assert().isEqualTo(1)
        warnings.single().formattedMessage.assert()
            .contains("PostgreSQL")
            .contains("primary")
            .contains("14.13 (Debian 14.13-1)")
            .contains("15")

        val supportedEvents = captureLogs {
            PostgresServerVersion.check("primary") { "17.0 (Debian 17.0-1.pgdg120+1)" }
            PostgresServerVersion.check("primary") { "15.0" }
            PostgresServerVersion.check("primary") { "15rc1" }
        }
        supportedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        supportedEvents.count { it.level == Level.DEBUG && "supported version" in it.formattedMessage }
            .assert().isEqualTo(3)

        val degradedEvents = captureLogs {
            PostgresServerVersion.check("primary") { "unrecognized" }
            PostgresServerVersion.check("primary") { null }
            PostgresServerVersion.check("primary") { throw SQLException("permission denied", "42501") }
        }
        degradedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        degradedEvents.count { it.level == Level.DEBUG }.assert().isEqualTo(3)
    }

    @Test
    fun `checkOnce and PostgresStore createSchemas probe at most once per store`() {
        val (dataSource, statement) = mockVersionDataSource("14.12")
        val guard = AtomicBoolean(false)
        val events = captureLogs {
            PostgresServerVersion.checkOnce(guard, dataSource, "primary")
            PostgresServerVersion.checkOnce(guard, dataSource, "primary")
        }
        events.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
        verify(exactly = 1) { statement.executeQuery(PostgresServerVersion.VERSION_QUERY) }

        val (emptyDs, _) = mockVersionDataSource(null, hasRow = false)
        PostgresServerVersion.readVersion(emptyDs).assert().isNull()

        // Through PostgresStore with ddl=NONE, opening multiple ports and running createSchemas probes once.
        val (storeDs, storeStmt) = mockVersionDataSource("14.11")
        val store = PostgresStore(StoreConfig("main", "postgres", ddl = Ddl.NONE), storeDs)
        store.checkpoints
        store.leases
        store.ledger
        store.reservations
        store.snapshots("shop")
        store.timers("shop", 4)
        val storeEvents = captureLogs { store.createSchemas() }
        storeEvents.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
        storeEvents.single { it.level == Level.WARN }.formattedMessage.assert().contains("main").contains("14.11")
        verify(exactly = 1) { storeStmt.executeQuery(PostgresServerVersion.VERSION_QUERY) }
    }

    @Test
    fun `failing PostgresStore version probe emits NodeStepFailed with class name only`() {
        val seen = mutableListOf<NodeStepFailed>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed) seen += event
            }
        }
        val (ds, stmt) = mockVersionDataSource("16.0")
        every { stmt.executeQuery(PostgresServerVersion.VERSION_QUERY) } throws
            SQLException("permission denied for secret_db", "42501")
        val store = PostgresStore(StoreConfig.of("primary", "postgres", ddl = Ddl.NONE, observer = observer), ds)
        store.checkServerVersionOnce()
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "primary", SQLException::class.java.name),
        )
    }
}
