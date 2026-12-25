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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.store.CoveredSnapshots
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * What a store asks about the commits of the connections it borrows ([pinReadCommitted]), and what [CommitCheck] does
 * about a `synchronous_commit` of `off` (#10377): the connection refused and ended, saying who set it; one warning in
 * development; nothing asked for what holds no fact.
 */
class PostgresCommitCheckTest {
    private val order = AggregateType("shop", "order")
    private val group = LeaseGroup.of("", "service")

    /** A pool of one physical connection, which it lends through a proxy of its own each time, as HikariCP does. */
    private class Pool(isolation: String = "read committed", commit: String = "on", source: String? = null) {
        val physical: PGConnection = mockk(relaxed = true)
        val statement: Statement = mockk(relaxed = true)
        val lent = mutableListOf<Connection>()

        /** The isolation levels the borrowers set. */
        val isolations = mutableListOf<Int>()

        /** How often a borrow asked the driver for the isolation level alone. */
        val shown = AtomicInteger()

        val dataSource: DataSource = mockk { every { connection } answers { lend() } }

        init {
            statement.answersSession(isolation, commit, source)
        }

        /** Asserts that the borrows so far asked for the session's settings [times] times. */
        fun asked(times: Int) = verify(exactly = times) { statement.executeQuery(SESSION_PROBE) }

        private fun lend(): Connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { isWrapperFor(PGConnection::class.java) } returns true
            every { unwrap(PGConnection::class.java) } returns physical
            every { createStatement() } returns statement
            every { transactionIsolation } answers {
                shown.incrementAndGet()
                Connection.TRANSACTION_READ_COMMITTED
            }
            every { transactionIsolation = any() } answers { isolations += firstArg<Int>() }
        }.also { lent += it }
    }

    private fun CommitCheck.over(pool: Pool): DataSource =
        PostgresTimeouts.timed(pool.dataSource, PostgresTimeouts.OPERATION, this)

    /** The refusal of a borrow from [source], which never got to its statement. */
    private fun refusedBy(source: DataSource): AsynchronousCommitException {
        var reached = false
        val refused = assertThrows<AsynchronousCommitException> { source.autoCommitted { reached = true } }
        refused.assert().isInstanceOf(StorageUnavailableException::class.java)
        reached.assert().isFalse()
        return refused
    }

    private fun warningsOf(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(CommitCheck::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    @ParameterizedTest
    @ValueSource(strings = ["on", "local", "remote_write", "remote_apply"])
    fun `a connection whose commits wait for the server's disk is asked once, in one round trip`(commit: String) {
        val pool = Pool(commit = commit)
        repeat(5) { pool.dataSource.autoCommitted { "ok" }.assert().isEqualTo("ok") }
        pool.asked(times = 1)
        pool.shown.get().assert().isEqualTo(0)
        pool.isolations.assert().isEmpty()
    }

    @Test
    fun `an off is refused, saying who set it and how to undo it`() {
        val onServer = "set it to on in postgresql.conf, with ALTER SYSTEM or on its command line"
        mapOf(
            "default" to "the server (default); $onServer",
            "environment variable" to "the server (environment variable); $onServer",
            "configuration file" to "the server (configuration file); $onServer",
            "command line" to "the server (command line); $onServer",
            "override" to "the server (override); $onServer",
            "global" to "the server, for every role; undo it with ALTER ROLE ALL RESET synchronous_commit",
            "database" to "the database; undo it with ALTER DATABASE ... RESET synchronous_commit",
            "user" to "the role; undo it with ALTER ROLE ... RESET synchronous_commit",
            "database user" to
                "the role in this database; undo it with ALTER ROLE ... IN DATABASE ... RESET synchronous_commit",
            "client" to "the connection's start; take it out of the JDBC URL's options",
            "session" to
                "a SET on the connection; take it out of the pool's init SQL or of the code that shares the pool",
            "interactive" to "interactive (pg_settings.source); set it to on there",
            null to "null (pg_settings.source); set it to on there",
        ).forEach { (source, setBy) ->
            refusedBy(Pool(commit = "off", source = source).dataSource).message.assert().describedAs("$source")
                .startsWith("synchronous_commit is off for Wow's commits: ")
                .endsWith(" Set by $setBy.")
        }
    }

    @Test
    fun `a refused connection is ended and given back, and refused again when the pool still lends it`() {
        val pool = Pool(commit = "off", source = "user")
        repeat(2) { refusedBy(pool.dataSource) }
        pool.asked(times = 2)
        pool.lent.assert().hasSize(2)
        pool.lent.forEach { connection ->
            verify(exactly = 1) { connection.abort(PostgresTimeouts.DIRECT) }
            verify(exactly = 1) { connection.close() }
        }

        pool.statement.answersSession()
        pool.dataSource.autoCommitted { "ok" }.assert().isEqualTo("ok")
    }

    @Test
    fun `what fails while a refused connection is ended and given back is suppressed on the refusal`() {
        val aborting = SQLException("abort is not supported", "0A000")
        val restoring = SQLException("This connection has been closed.", "08003")
        val closing = SQLException("This connection has been closed.", "08003")
        val connection = mockk<Connection>(relaxed = true) {
            answersSession(commit = "off", source = "session")
            every { autoCommit } returns false
            every { abort(any()) } throws aborting
            every { autoCommit = false } throws restoring
            every { close() } throws closing
        }
        val source = mockk<DataSource> { every { this@mockk.connection } returns connection }

        refusedBy(source).suppressed.toList().assert().containsExactly(aborting, restoring, closing)
    }

    @Test
    fun `a store in development warns once, and another store still refuses the connection it let pass`() {
        val first = Pool(commit = "off", source = "user")
        val second = Pool(commit = "off", source = "user")
        val development = CommitCheck("main", development = true)
        val warnings = warningsOf {
            listOf(first, second, first).forEach { pool ->
                development.over(pool).autoCommitted { "ok" }.assert().isEqualTo("ok")
            }
        }
        warnings.single().assert()
            .startsWith("synchronous_commit is off for the commits of the store main (wow.stores.main): ")
            .contains("Set by the role;")
            .endsWith("Outside development the store refuses it.")
        // It has nothing left to say: the second connection is asked for its isolation level alone.
        first.asked(times = 1)
        second.asked(times = 0)
        second.shown.get().assert().isEqualTo(1)
        (first.lent + second.lent).forEach { verify(exactly = 0) { it.abort(any()) } }

        warningsOf { CommitCheck("other", development = true).over(first).autoCommitted { "ok" } }
            .single().assert().contains("wow.stores.other")
        val production = CommitCheck("audit", development = false)
        listOf(first, second).forEach { pool ->
            refusedBy(production.over(pool)).message.assert()
                .contains("the store audit (wow.stores.audit)")
                .endsWith(" Or run the node for development.")
        }
    }

    @Test
    fun `a store of snapshots alone asks nothing, and refuses the same connection once it holds more`() {
        val pool = Pool(commit = "off", source = "user")
        val commits = CommitCheck("main", development = false, holdsFacts = false)
        repeat(3) { commits.over(pool).autoCommitted { "ok" }.assert().isEqualTo("ok") }
        pool.asked(times = 0)
        pool.shown.get().assert().isEqualTo(1)

        commits.requireDurable()
        refusedBy(commits.over(pool))
        pool.asked(times = 1)
    }

    @Test
    fun `a borrow that writes no fact asks nothing, and does not vouch for the connection`() {
        val pool = Pool(commit = "off", source = "user")
        pool.dataSource.autoCommitted(readCommitted = false) { "query" }.assert().isEqualTo("query")
        pool.shown.get().assert().isEqualTo(0)
        repeat(2) { pool.dataSource.autoCommitted(durable = false) { "index" }.assert().isEqualTo("index") }
        pool.shown.get().assert().isEqualTo(1)
        pool.asked(times = 0)

        refusedBy(pool.dataSource)
    }

    @Test
    fun `a connection at another isolation level is asked, pinned and given back at every borrow`() {
        mapOf(
            "read uncommitted" to Connection.TRANSACTION_READ_UNCOMMITTED,
            "repeatable read" to Connection.TRANSACTION_REPEATABLE_READ,
            "serializable" to Connection.TRANSACTION_SERIALIZABLE,
        ).forEach { (isolation, level) ->
            val pool = Pool(isolation = isolation)
            repeat(2) { pool.dataSource.autoCommitted { "ok" }.assert().isEqualTo("ok") }
            pool.asked(times = 2)
            pool.isolations.assert().describedAs(isolation).containsExactly(
                Connection.TRANSACTION_READ_COMMITTED,
                level,
                Connection.TRANSACTION_READ_COMMITTED,
                level,
            )
        }
    }

    @Test
    fun `an answer that says nothing fails the borrow and is not remembered`() {
        val pool = Pool()
        fun failure(): String? =
            assertThrows<IllegalStateException> { pool.dataSource.autoCommitted { "ok" } }.message

        pool.statement.answersSession(isolation = "snapshot")
        failure().assert().isEqualTo("PostgreSQL answers an isolation level Wow does not know: snapshot.")
        pool.statement.answersSession(isolation = null)
        failure().assert().isEqualTo("PostgreSQL answers an isolation level Wow does not know: null.")
        pool.statement.answersSession(commit = null)
        failure().assert().isEqualTo("PostgreSQL answers no synchronous_commit.")
        val noRow = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        every { pool.statement.executeQuery(SESSION_PROBE) } returns noRow
        failure().assert().startsWith("PostgreSQL answers no row to ")
        val denied = SQLException("permission denied", "42501")
        every { pool.statement.executeQuery(SESSION_PROBE) } throws denied
        val thrown: Throwable = assertThrows<SQLException> { pool.dataSource.autoCommitted { "ok" } }
        thrown.assert().isSameAs(denied)
        // Asked each time, and none ended: nothing was found wrong with the connection.
        pool.asked(times = 5)
        pool.lent.forEach { verify(exactly = 0) { it.abort(any()) } }

        pool.statement.answersSession()
        repeat(2) { pool.dataSource.autoCommitted { "ok" }.assert().isEqualTo("ok") }
        pool.asked(times = 6)
    }

    @Test
    fun `a data source refuses unless its store says otherwise, and a store's is its own`() {
        val source = Pool().dataSource
        source.commits.assert().isSameAs(CommitCheck.REFUSING)
        PostgresTimeouts.timed(source).commits.assert().isSameAs(CommitCheck.REFUSING)

        val commits = CommitCheck("main", development = true)
        val timed = PostgresTimeouts.timed(source, PostgresTimeouts.OPERATION, commits)
        timed.commits.assert().isSameAs(commits)
        PostgresTimeouts.unwrap(timed).assert().isSameAs(source)
        PostgresTimeouts.timed(source, PostgresTimeouts.OPERATION, commits).assert().isNotSameAs(timed)
    }

    @Test
    fun `what writes beside the stores borrows as they do`() {
        PostgresConnections.use(Pool().dataSource) { "ok" }.assert().isEqualTo("ok")
        val off = Pool(commit = "off", source = "user")
        assertThrows<AsynchronousCommitException> { PostgresConnections.use(off.dataSource) { "ok" } }
            .message.assert().contains("Set by the role;")
    }

    @Test
    fun `every port of a store but its snapshots refuses such a connection`() {
        val scope = ReservationScope.of(order, "t", "order-no")
        refuses("log") {
            it.log("shop", 1)
            it.createSchemas()
        }
        refuses("timers") {
            it.timers("shop", 1)
            it.createSchemas()
        }
        refuses("checkpoints") {
            it.checkpoints
            it.createSchemas()
        }
        refuses("leases") {
            it.leases
            it.createSchemas()
        }
        refuses("ledger") {
            it.ledger
            it.createSchemas()
        }
        refuses("reservations") { it.reservations.read(scope, scope.digestOf("ORD-1")) }
        // Without the checkpoints opened as a port: what covers snapshots is a checkpoint all the same (#10968).
        val covering = { store: PostgresStore -> store.facet(CoveredSnapshots::class.java)!!.cover("shop") }
        refuses("the life of covering checkpoints") { covering(it).life() }
        refuses("covering checkpoints") {
            covering(it).saveAll("life", CheckpointGroup.of(group), listOf(Checkpoint.of("wow.snapshot", 0, 1)))
        }

        val pool = Pool(commit = "off", source = "user")
        val store = storeOver(pool)
        val snapshots = store.snapshots("shop")
        store.createSchemas()
        runBlocking { snapshots.load(order.ref("t", "o-1")) }.assert().isNull()
        pool.asked(times = 0)
        // The snapshots follow the store: once it holds a log, they borrow no such connection either.
        store.log("shop", 1)
        assertThrows<AsynchronousCommitException> { runBlocking { snapshots.load(order.ref("t", "o-1")) } }
    }

    private fun storeOver(pool: Pool): PostgresStore =
        PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE, ddl = Ddl.NONE), pool.dataSource)

    private fun refuses(port: String, call: suspend (PostgresStore) -> Unit) {
        val store = storeOver(Pool(commit = "off", source = "user"))
        assertThrows<AsynchronousCommitException>(port) { runBlocking { call(store) } }
            .message.assert().describedAs(port).contains("the store main (wow.stores.main)")
    }

    @Test
    fun `a lease call fails on such a connection, and the next one asks the pool for another`(): Unit = runBlocking {
        val pool = Pool(commit = "off", source = "database")
        val store = storeOver(pool)
        assertThrows<AsynchronousCommitException> { store.leases.owners(group) }.message.assert()
            .contains("the store main (wow.stores.main)")
            .contains("Set by the database;")
        val refused = pool.lent.single()
        verify(exactly = 1) { refused.abort(PostgresTimeouts.DIRECT) }
        verify(exactly = 1) { refused.close() }

        pool.statement.answersSession()
        store.leases.owners(group).assert().isEmpty()
        pool.lent.assert().hasSize(2)
        store.close()
    }
}
