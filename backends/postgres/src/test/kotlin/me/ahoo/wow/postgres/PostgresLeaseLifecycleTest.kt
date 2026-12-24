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
import io.mockk.verifyOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A PostgreSQL store gives back the connection its leases keep when it is closed, and nothing of the pool's. */
class PostgresLeaseLifecycleTest {
    private val borrowed = mutableListOf<Connection>()
    private val source = mockk<DataSource>(relaxed = true) {
        every { connection } answers {
            val rows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
            val statement = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            mockk<Connection>(relaxed = true) {
                answersSession()
                every { autoCommit } returns true
                every { prepareStatement(any<String>()) } returns statement
            }.also { borrowed += it }
        }
    }

    @Test
    fun `each store closed should give back the one connection its leases kept, once`(): Unit = runBlocking {
        repeat(3) { index ->
            val store = PostgresStore(StoreConfig.of("lease-$index", "postgres"), source)
            store.leases.owners(LeaseGroup.of("", "service")).assert().isEmpty()
            store.leases.owners(LeaseGroup.of("", "service")).assert().isEmpty()
            store.close()
            store.close()
        }
        // One connection kept per store, each given back once when its store closed.
        borrowed.size.assert().isEqualTo(3)
        borrowed.forEach { connection -> verify(exactly = 1) { connection.close() } }
    }

    @Test
    fun `a closed store's leases should refuse an operation, and borrow no connection`(): Unit = runBlocking {
        val store = PostgresStore(StoreConfig.of("lease", "postgres"), source)
        val leases = store.leases
        store.close()
        assertThrows<IllegalStateException> {
            leases.owners(
                LeaseGroup.of("", "service")
            )
        }.message.assert().contains("closed")
        borrowed.assert().isEmpty()
    }

    /** A connection whose lease statements find no row, or run [query] when given one. */
    private fun connection(query: (() -> ResultSet)? = null): Connection {
        val rows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } answers { query?.invoke() ?: rows }
        }
        return mockk(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } returns statement
        }
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a close should abort an operation that does not end within its bound, and give its connection back`(): Unit =
        runBlocking {
            val running = CountDownLatch(1)
            val aborted = CountDownLatch(1)
            val hung = connection {
                running.countDown()
                aborted.await()
                throw SQLException("An I/O error occurred while sending to the backend.", "08006")
            }
            every { hung.abort(any()) } answers { aborted.countDown() }
            val source = mockk<DataSource> { every { connection } returns hung }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO, closeTimeout = 50.milliseconds)
            val owners = async(Dispatchers.Default) { runCatching { leases.owners(LeaseGroup.of("", "service")) } }
            running.await()
            leases.close()
            // Aborted, then given back; the operation fails as on a broken connection, and a later one is refused.
            verifyOrder {
                hung.abort(any())
                hung.close()
            }
            owners.await().exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
            assertThrows<IllegalStateException> {
                leases.owners(
                    LeaseGroup.of("", "service")
                )
            }.message.assert().contains("closed")
        }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a claim lent its connection after a close stopped waiting should give it back unused, and fail`(): Unit =
        runBlocking {
            val borrowing = CountDownLatch(1)
            val lent = CountDownLatch(1)
            val late = connection()
            val source = mockk<DataSource> {
                every { connection } answers {
                    borrowing.countDown()
                    lent.await()
                    late
                }
            }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO, closeTimeout = 50.milliseconds)
            val claim = async(Dispatchers.Default) {
                runCatching { leases.acquire(LeaseGroup.of("", "service"), 0, "node-a", 30.seconds) }
            }
            borrowing.await()
            leases.close()
            lent.countDown()
            claim.await().exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("closed")
            // Given back once, and no statement prepared: no lease is written by a node whose stores are closed.
            verify(exactly = 1) { late.close() }
            verify(exactly = 0) { late.prepareStatement(any<String>()) }
        }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a close that stopped waiting should try both the abort and the give-back, never throwing`(): Unit =
        runBlocking {
            val running = CountDownLatch(1)
            val ended = CountDownLatch(1)
            val hung = connection {
                running.countDown()
                ended.await()
                throw SQLException("This connection has been closed.", "08003")
            }
            every { hung.abort(any()) } throws SQLException("abort is not supported", "0A000")
            every { hung.close() } answers {
                ended.countDown()
                throw SQLException("This connection has been closed.", "08003")
            }
            val source = mockk<DataSource> { every { connection } returns hung }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO, closeTimeout = 50.milliseconds)
            val owners = async(Dispatchers.Default) { runCatching { leases.owners(LeaseGroup.of("", "service")) } }
            running.await()
            leases.close()
            verifyOrder {
                hung.abort(any())
                hung.close()
            }
            owners.await().exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
        }

    @Test
    fun `a store whose leases never ran should close without borrowing a connection`() {
        PostgresStore(StoreConfig.of("lease", "postgres"), source).apply { leases }.close()
        borrowed.assert().isEmpty()
    }

    @Test
    fun `borrow closes connection when enabling autoCommit fails and attaches close failure as suppressed`(): Unit =
        runBlocking {
            val primary = SQLException("broken connection", "08006")
            val closeError = SQLException("close failed", "08003")
            val broken = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns false
                every { autoCommit = true } throws primary
                every { close() } throws closeError
            }
            val source = mockk<DataSource> { every { connection } returns broken }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO)

            val failure = assertThrows<StorageUnavailableException> { leases.owners(LeaseGroup.of("", "service")) }
            causesOf(failure).firstOrNull { it === primary }.assert().isSameAs(primary)
            primary.suppressed.toList().assert().containsExactly(closeError)
            verify(exactly = 1) { broken.close() }
            leases.close()
        }

    @Test
    fun `borrow enables autoCommit on a connection from an auto-commit-false pool and restores it on close`(): Unit =
        runBlocking {
            val manual = connection().also { every { it.autoCommit } returns false }
            val source = mockk<DataSource> { every { connection } returns manual }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO)

            leases.owners(LeaseGroup.of("", "service")).assert().isEmpty()
            leases.close()
            verifyOrder {
                manual.autoCommit = true
                manual.autoCommit = false
                manual.close()
            }
        }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `borrow after close restores autoCommit before returning connection to an auto-commit-false pool`(): Unit =
        runBlocking {
            val borrowing = CountDownLatch(1)
            val lent = CountDownLatch(1)
            val late = connection().also { every { it.autoCommit } returns false }
            val source = mockk<DataSource> {
                every { connection } answers {
                    borrowing.countDown()
                    lent.await()
                    late
                }
            }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO, closeTimeout = 50.milliseconds)
            val claim = async(Dispatchers.Default) {
                runCatching { leases.acquire(LeaseGroup.of("", "service"), 0, "node-a", 30.seconds) }
            }
            borrowing.await()
            leases.close()
            lent.countDown()
            claim.await().exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("closed")
            verifyOrder {
                late.autoCommit = true
                late.autoCommit = false
                late.close()
            }
        }

    @Test
    fun `transient failure restores autoCommit before closing an open connection from an auto-commit-false pool`(): Unit =
        runBlocking {
            val failing = connection {
                throw SQLException("Connection reset.", "08006")
            }.also {
                every { it.autoCommit } returns false
                every { it.isClosed } returns false
            }
            val source = mockk<DataSource> { every { connection } returns failing }
            val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO)

            assertThrows<StorageUnavailableException> { leases.owners(LeaseGroup.of("", "service")) }
            verifyOrder {
                failing.autoCommit = true
                failing.autoCommit = false
                failing.close()
            }
            leases.close()
        }

    @Test
    fun `close still closes connection when restoring autoCommit fails`(): Unit = runBlocking {
        val restoreError = SQLException("cannot restore autoCommit", "08006")
        val manual = connection().also {
            every { it.autoCommit } returns false
            every { it.isClosed } returns false
            every { it.autoCommit = false } throws restoreError
        }
        val source = mockk<DataSource> { every { connection } returns manual }
        val leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO)

        leases.owners(LeaseGroup.of("", "service")).assert().isEmpty()
        val thrown: Throwable = assertThrows<SQLException> { leases.close() }
        thrown.assert().isSameAs(restoreError)
        verify(exactly = 1) { manual.close() }
    }

    @Test
    fun `close skips restoring autoCommit when connection came from an auto-commit-true pool or is already closed`(): Unit =
        runBlocking {
            val autoTrue = connection()
            val closedAlready = connection().also {
                every { it.autoCommit } returns false
                every { it.isClosed } returns true
            }
            val storeTrue = PostgresLeaseStore(
                mockk { every { connection } returns autoTrue },
                dispatcher = Dispatchers.IO,
            )
            storeTrue.owners(LeaseGroup.of("", "service")).assert().isEmpty()
            storeTrue.close()
            verify(exactly = 0) { autoTrue.autoCommit = false }
            verify(exactly = 1) { autoTrue.close() }

            val storeClosed = PostgresLeaseStore(
                mockk { every { connection } returns closedAlready },
                dispatcher = Dispatchers.IO,
            )
            storeClosed.owners(LeaseGroup.of("", "service")).assert().isEmpty()
            storeClosed.close()
            verify(exactly = 0) { closedAlready.autoCommit = false }
            verify(exactly = 1) { closedAlready.close() }
        }

    @Test
    fun `borrow skips restoring autoCommit when connection is already closed on failure`(): Unit = runBlocking {
        val late = connection().also {
            every { it.autoCommit } returns false
            every { it.isClosed } returns true
        }
        lateinit var leases: PostgresLeaseStore
        val source = mockk<DataSource> {
            every { connection } answers {
                runBlocking { leases.closeWithin() }
                late
            }
        }
        leases = PostgresLeaseStore(source, dispatcher = Dispatchers.IO)

        assertThrows<IllegalStateException> { leases.owners(LeaseGroup.of("", "service")) }
            .message.assert().contains("closed")
        verify(exactly = 1) { late.autoCommit = true }
        verify(exactly = 0) { late.autoCommit = false }
        verify(exactly = 1) { late.close() }
    }

    @Test
    fun `non-transient failure keeps an open connection and drops a closed one`(): Unit = runBlocking {
        val openFailing = connection { throw SQLException("syntax error", "42601") }.also {
            every { it.autoCommit } returns false
            every { it.isClosed } returns false
        }
        val openStore = PostgresLeaseStore(
            mockk { every { connection } returns openFailing },
            dispatcher = Dispatchers.IO,
        )
        assertThrows<SQLException> { openStore.owners(LeaseGroup.of("", "service")) }
        verify(exactly = 0) { openFailing.close() }
        openStore.close()
        verifyOrder {
            openFailing.autoCommit = true
            openFailing.autoCommit = false
            openFailing.close()
        }

        val closedFailing = connection { throw SQLException("syntax error", "42601") }.also {
            every { it.autoCommit } returns false
            every { it.isClosed } returns true
        }
        val closedStore = PostgresLeaseStore(
            mockk { every { connection } returns closedFailing },
            dispatcher = Dispatchers.IO,
        )
        assertThrows<SQLException> { closedStore.owners(LeaseGroup.of("", "service")) }
        verify(exactly = 0) { closedFailing.autoCommit = false }
        verify(exactly = 1) { closedFailing.close() }
        closedStore.close()
    }

    @Test
    fun `borrow pins READ COMMITTED and restores original isolation on release and on close-during-borrow`(): Unit =
        runBlocking {
            val repeatable = connection().also {
                it.answersSession(isolation = "repeatable read")
            }
            val store = PostgresLeaseStore(
                mockk { every { connection } returns repeatable },
                dispatcher = Dispatchers.IO,
            )
            store.owners(LeaseGroup.of("", "service")).assert().isEmpty()
            store.close()
            verifyOrder {
                repeatable.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                repeatable.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                repeatable.close()
            }

            // On close-during-borrow (borrow throws), original isolation is restored before closing.
            val late = connection().also {
                it.answersSession(isolation = "serializable")
            }
            lateinit var closing: PostgresLeaseStore
            val source = mockk<DataSource> {
                every { connection } answers {
                    runBlocking { closing.closeWithin() }
                    late
                }
            }
            closing = PostgresLeaseStore(source, dispatcher = Dispatchers.IO)
            assertThrows<IllegalStateException> { closing.owners(LeaseGroup.of("", "service")) }
                .message.assert().contains("closed")
            verifyOrder {
                late.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                late.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
                late.close()
            }
        }
}
