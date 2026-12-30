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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A lease call's borrow of a new connection, after the pinned one was lost, waits for the pool at most what is left of
 * the call's bound, one lending at a time (#10101); a statement the server cancelled loses no pinned connection.
 */
class PostgresLeaseBorrowTest {
    private val group = LeaseGroup.of("", "service")

    /** A connection that was not in autocommit, at `REPEATABLE READ`, as a pool may lend one. */
    private fun connection(): Connection = mockk(relaxed = true) {
        every { autoCommit } returns false
        answersSession(isolation = "repeatable read")
    }

    /** A pool that lends [connection] once [lend] is counted down, counting each time it is asked in [asked]. */
    private fun pool(
        connection: Connection,
        lend: CountDownLatch,
        asked: IntArray,
        borrowing: CompletableDeferred<Unit>? = null,
    ): DataSource = mockk(relaxed = true) {
        every { getConnection() } answers {
            asked[0]++
            borrowing?.complete(Unit)
            lend.await()
            connection
        }
    }

    @Test
    fun `a borrow that outlasts the call's time fails within it, and the next call takes the late connection`(): Unit =
        runBlocking {
            val connection = connection()
            val lend = CountDownLatch(1)
            val asked = IntArray(1)
            val store = PostgresLeaseStore(pool(connection, lend, asked))
            val started = TimeSource.Monotonic.markNow()
            val failure = assertThrows<StorageUnavailableException> {
                store.renew(group, listOf(0), "node", 200.milliseconds)
            }
            started.elapsedNow().assert().isLessThan(1.seconds)
            generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLTimeoutException>().first()
                .message.assert().contains("no connection")
            verify(exactly = 0) { connection.prepareStatement(any<String>()) }
            // Calls whose time runs out while the pool still lends ask it no more: one lending at a time.
            repeat(3) { assertThrows<StorageUnavailableException> { store.owners(group) } }
            asked[0].assert().isEqualTo(1)
            lend.countDown()
            // Lent late: the next call takes it, without asking the pool again, and keeps it.
            store.owners(group).assert().isEmpty()
            store.owners(group).assert().isEmpty()
            asked[0].assert().isEqualTo(1)
            verify(exactly = 0) { connection.close() }
        }

    @Test
    fun `a connection the pool lends after the store's close goes back unused, as the pool lent it`(): Unit =
        runBlocking {
            val connection = connection()
            val lend = CountDownLatch(1)
            val store = PostgresLeaseStore(pool(connection, lend, IntArray(1)))
            assertThrows<StorageUnavailableException> { store.renew(group, listOf(0), "node", 100.milliseconds) }
            store.close()
            verify(exactly = 0) { connection.close() }
            lend.countDown()
            // Its autocommit flag and isolation, set for the store, are restored before it goes back.
            verify(timeout = 3_000) { connection.close() }
            verify { connection.autoCommit = false }
            verify { connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ }
            verify(exactly = 0) { connection.prepareStatement(any<String>()) }
            assertThrows<IllegalStateException> { store.owners(group) }.message.assert().contains("closed")
        }

    @Test
    fun `a statement the server cancelled keeps the pinned connection, and one that failed is given back`(): Unit =
        runBlocking {
            listOf("57014" to true, "55P03" to true, "08006" to false).forEach { (state, kept) ->
                val failure = SQLException("The statement failed.", state)
                val connection = connection()
                every { connection.isClosed } returns false
                val asked = IntArray(1)
                val store = PostgresLeaseStore(pool(connection, CountDownLatch(0), asked))
                store.owners(group).assert().isEmpty()
                every { connection.prepareStatement(any<String>()) } throws failure andThen
                    mockk<PreparedStatement>(relaxed = true)
                val thrown = assertThrows<StorageUnavailableException> { store.owners(group) }
                generateSequence<Throwable>(thrown) { it.cause }.toList().assert().contains(failure)
                store.owners(group).assert().isEmpty()
                asked[0].assert().describedAs("connections borrowed after $state").isEqualTo(if (kept) 1 else 2)
                verify(exactly = if (kept) 0 else 1) { connection.close() }
            }
        }

    @Test
    fun `a lending that failed with no call waiting is passed over, and the next call asks the pool again`(): Unit =
        runBlocking {
            val connection = connection()
            val lend = CountDownLatch(1)
            var asked = 0
            val source = mockk<DataSource>(relaxed = true) {
                every { getConnection() } answers {
                    if (asked++ == 0) {
                        lend.await()
                        throw SQLTransientConnectionException("The pool timed out.")
                    }
                    connection
                }
            }
            val store = PostgresLeaseStore(source)
            assertThrows<StorageUnavailableException> { store.renew(group, listOf(0), "node", 100.milliseconds) }
            lend.countDown()
            // The first lending fails after its call gave up; the next call does not take its failure.
            Thread.sleep(300)
            store.owners(group).assert().isEmpty()
            asked.assert().isEqualTo(2)
        }

    @Test
    fun `a close that stops waiting for a call still borrowing gives back what the pool lends after both`(): Unit =
        runBlocking {
            val connection = connection()
            val lend = CountDownLatch(1)
            val borrowing = CompletableDeferred<Unit>()
            val store = PostgresLeaseStore(
                pool(connection, lend, IntArray(1), borrowing),
                closeTimeout = 100.milliseconds,
            )
            val waiting = async(Dispatchers.IO) {
                runCatching { store.renew(group, listOf(0), "node", 500.milliseconds) }
            }
            withTimeout(3.seconds) { borrowing.await() }
            // The call holds the store's turn while it waits for the pool: the close stops waiting for it.
            store.closeWithin()
            waiting.await().exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
            verify(exactly = 0) { connection.close() }
            lend.countDown()
            // Both the close and the call that gave up give it back: the pool gets it once.
            verify(timeout = 3_000, exactly = 1) { connection.close() }
            verify(exactly = 0) { connection.prepareStatement(any<String>()) }
        }

    @Test
    fun `a borrow is bounded by the operation timeout when the ttl is longer`(): Unit = runBlocking {
        val store = PostgresLeaseStore(
            pool(connection(), CountDownLatch(1), IntArray(1)),
            operationTimeout = 300.milliseconds,
        )
        val started = TimeSource.Monotonic.markNow()
        assertThrows<StorageUnavailableException> { store.renew(group, listOf(0), "node", 30.seconds) }
        started.elapsedNow().assert().isLessThan(2.seconds)
    }

    @Test
    fun `a store's leases are bounded by its operation timeout`(): Unit = runBlocking {
        val source = pool(connection(), CountDownLatch(1), IntArray(1))
        val leases = PostgresStore(StoreConfig.of("primary", "postgres"), source, operationTimeout = 300.milliseconds)
            .leases
        val started = TimeSource.Monotonic.markNow()
        assertThrows<StorageUnavailableException> { leases.release(group, 0, "node") }
        started.elapsedNow().assert().isLessThan(2.seconds)
    }

    @Test
    fun `a store on a dispatcher of one thread borrows a connection the pool lends a little later`(): Unit =
        runBlocking {
            val one = Executors.newSingleThreadExecutor()
            try {
                val lend = CountDownLatch(1)
                val asked = IntArray(1)
                val store = PostgresLeaseStore(
                    pool(connection(), lend, asked),
                    dispatcher = one.asCoroutineDispatcher(),
                )
                Thread.ofVirtual().start {
                    Thread.sleep(100)
                    lend.countDown()
                }
                store.renew(group, listOf(0), "node", 5.seconds).assert().isEmpty()
                asked[0].assert().isEqualTo(1)
            } finally {
                one.shutdownNow()
            }
        }
}
