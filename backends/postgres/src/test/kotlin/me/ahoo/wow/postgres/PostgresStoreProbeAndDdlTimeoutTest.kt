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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PostgresStoreProbeAndDdlTimeoutTest {
    private fun store(dataSource: DataSource): PostgresStore =
        PostgresStore(StoreConfig.of("primary", "postgres"), dataSource)

    @Test
    fun `probe succeeds for valid connection, refuses invalid, and translates transient SQLException`(): Unit =
        runBlocking {
            val connection = mockk<Connection>(relaxed = true)
            val dataSource = mockk<DataSource>()
            every { dataSource.connection } returns connection
            every { connection.isValid(1) } returns true

            val store = store(dataSource)
            store.durable.assert().isTrue()
            store.probe()
            verify(exactly = 1) { connection.close() }

            every { connection.isValid(1) } returns false
            assertThrows<IllegalStateException> {
                runBlocking { store(dataSource).probe() }
            }.message.assert().contains("answered no valid connection")

            val transient = SQLTransientConnectionException("pool exhausted", "08001")
            every { dataSource.connection } throws transient
            val unavailable = assertThrows<StorageUnavailableException> {
                runBlocking { store(dataSource).probe() }
            }
            causesOf(unavailable).any { it === transient }.assert().isTrue()

            val broken = mockk<Connection>(relaxed = true)
            val isValidFailure = SQLTransientConnectionException("socket closed", "08006")
            every { dataSource.connection } returns broken
            every { broken.isValid(1) } throws isValidFailure
            val unavailableOnValidate = assertThrows<StorageUnavailableException> {
                runBlocking { store(dataSource).probe() }
            }
            causesOf(unavailableOnValidate).any { it === isValidFailure }.assert().isTrue()
            verify(exactly = 1) { broken.close() }
        }

    @Test
    fun `probe interrupts blocking connection checkout when caller times out`(): Unit = runBlocking {
        val dataSource = mockk<DataSource>()
        val entered = CompletableDeferred<Unit>()
        val interrupted = CountDownLatch(1)
        every { dataSource.connection } answers {
            entered.complete(Unit)
            try {
                Thread.sleep(10_000)
                mockk<Connection>(relaxed = true)
            } catch (ex: InterruptedException) {
                interrupted.countDown()
                Thread.currentThread().interrupt()
                throw SQLTransientConnectionException("interrupted during checkout", ex)
            }
        }

        // The caller gives up only once the checkout is blocking: a timeout that fired before the probe reached it would
        // test nothing, and an unbounded wait for it hung the build (#8618, as #8594 for MongoDB). Giving up is what its
        // timeout does.
        val caller = launch { store(dataSource).probe() }
        val reached = withTimeoutOrNull(5.seconds) { entered.await() }
        caller.cancelAndJoin()
        reached.assert().describedAs("the probe reached its connection checkout within 5 seconds").isNotNull()
        interrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
    }

    @Test
    fun `PostgresTimeouts ddl restores timeout and suppresses restore failure onto primary exception`() {
        val connection = mockk<Connection>(relaxed = true)
        every { connection.networkTimeout } returns 30_000

        val ok = PostgresTimeouts.ddl(connection) { "done" }
        ok.assert().isEqualTo("done")
        val ddlTimeoutMs = PostgresTimeouts.DDL.inWholeMilliseconds.toInt()
        verify(exactly = 1) { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, ddlTimeoutMs) }
        verify(exactly = 1) { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, 30_000) }

        val root = SQLException("socket read timed out", "08006")
        val closed = SQLException("This connection has been closed.", "08003")
        every { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, 30_000) } throws closed

        val thrown = assertThrows<SQLException> {
            PostgresTimeouts.ddl(connection) { throw root }
        }
        (thrown as Any).assert().isSameAs(root)
        thrown.suppressed.map { it }.assert().containsExactly(closed)

        val cleanupFailure = assertThrows<SQLException> {
            PostgresTimeouts.ddl(connection) { Unit }
        }
        (cleanupFailure as Any).assert().isSameAs(closed)
    }

    @Test
    fun `PostgresEventLog appendedElsewhere reads heads and handedOff checks partition bounds`(): Unit = runBlocking {
        val connection = mockk<Connection>(relaxed = true)
        val statement = mockk<PreparedStatement>(relaxed = true)
        val rows = mockk<ResultSet>(relaxed = true)
        val dataSource = mockk<DataSource>()
        every { dataSource.connection } returns connection
        connection.answersSession()
        every { connection.autoCommit } returns true
        every { connection.prepareStatement(any()) } returns statement
        every { statement.executeQuery() } returns rows
        every { rows.next() } returnsMany listOf(true, true, true, false)
        every { rows.getInt(1) } returnsMany listOf(0, 1, 2)
        every { rows.getLong(2) } returnsMany listOf(5L, 2L, 0L)
        every { rows.wasNull() } returns false

        val log = PostgresEventLog(dataSource, "shop", partitions = 4)
        log.appendedElsewhere(mapOf(0 to 3L, 1 to 2L, 2 to 0L)).assert().containsExactly(0)
        log.handedOff(0)
        assertThrows<IllegalArgumentException> { log.handedOff(-1) }
        assertThrows<IllegalArgumentException> { log.handedOff(4) }
    }

    @Test
    fun `PostgresFormat creating runs ddl with timeout restore suppression`() {
        val connection = mockk<Connection>(relaxed = true)
        val statement = mockk<PreparedStatement>(relaxed = true)
        val rows = mockk<ResultSet>(relaxed = true)
        every { connection.networkTimeout } returns 30_000
        every { connection.autoCommit } returns true
        every { connection.prepareStatement(any()) } returns statement
        every { statement.executeQuery() } returns rows
        every { rows.next() } returns true
        every { rows.getBoolean(1) } returns true

        PostgresFormat.creating(connection, "events") { "created" }.assert().isEqualTo("created")
        verify(atLeast = 1) { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, 30_000) }

        val root = SQLException("ddl timed out", "08006")
        val closed = SQLException("connection closed", "08003")
        every { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, 30_000) } throws closed

        val thrown = assertThrows<SQLException> {
            PostgresFormat.creating(connection, "events") { throw root }
        }
        (thrown as Any).assert().isSameAs(root)
        thrown.suppressed.map { it }.assert().containsExactly(closed)
    }
}
