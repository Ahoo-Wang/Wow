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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLTimeoutException
import java.util.concurrent.CountDownLatch
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A lease call takes at most its TTL, the wait for the store's one connection included, and a release, a leave and a
 * read of the owners or members hold that connection at most the shortest TTL the store was given (#9796).
 */
class PostgresLeaseCallBoundTest {
    private val group = LeaseGroup.of("", "service")

    /** A connection whose first query waits for [release] once [entered]; every other statement answers at once. */
    private fun gatedConnection(entered: CountDownLatch, release: CountDownLatch): Connection {
        val rows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        var first = true
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } answers {
                if (first) {
                    first = false
                    entered.countDown()
                    release.await()
                }
                rows
            }
        }
        return mockk(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } returns statement
        }
    }

    @Test
    fun `a renewal queued behind a read whose reply hangs fails within its ttl`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = gatedConnection(entered, release)
        val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
        val store = PostgresLeaseStore(source)
        val holding = async(Dispatchers.IO) { store.owners(group) }
        entered.await()
        try {
            val started = TimeSource.Monotonic.markNow()
            val failure = assertThrows<StorageUnavailableException> {
                withTimeout(5.seconds) { store.renew(group, listOf(0), "node", 200.milliseconds) }
            }
            // Coroutines may copy the failure on its way up (stack-trace recovery): the timeout is in its causes.
            val timeout = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLTimeoutException>()
            timeout.first().message.assert().contains("busy")
            started.elapsedNow().assert().isLessThan(2.seconds)
            // The read ahead keeps the connection: the renewal that gave up neither closed nor took it.
            verify(exactly = 0) { connection.close() }
        } finally {
            release.countDown()
            holding.await()
        }
        // The connection is free again: the next renewal runs on it.
        store.renew(group, listOf(0), "node", 200.milliseconds).assert().isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["renew", "release"])
    fun `a call waits for the connection at most the store's operation timeout, its ttl longer or none`(call: String): Unit =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val connection = gatedConnection(entered, release)
            val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
            val store = PostgresLeaseStore(source, operationTimeout = 300.milliseconds)
            val holding = async(Dispatchers.IO) { store.owners(group) }
            entered.await()
            try {
                val started = TimeSource.Monotonic.markNow()
                assertThrows<StorageUnavailableException> {
                    withTimeout(5.seconds) {
                        // A renewal's TTL longer than the operation timeout; a release, before any TTL, none.
                        if (call == "renew") {
                            store.renew(group, listOf(0), "node", 30.seconds)
                        } else {
                            store.release(group, 0, "node")
                        }
                    }
                }
                started.elapsedNow().assert().isLessThan(2.seconds)
            } finally {
                release.countDown()
                holding.await()
            }
        }

    @ParameterizedTest
    @ValueSource(strings = ["owners", "members", "release", "leave"])
    fun `a call that gives no ttl waits for its reply at most the shortest ttl the store was given`(call: String) =
        runBlocking {
            val connection = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { networkTimeout } returns 0
            }
            val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
            val store = PostgresLeaseStore(source)
            suspend fun run() = when (call) {
                "owners" -> store.owners(group)
                "members" -> store.members("service", "")
                "release" -> store.release(group, 0, "node")
                else -> store.leave("service", "node", "")
            }
            // Before any ttl, the store's operation timeout bounds it, the connection having none of its own.
            run()
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 29_001..30_000 }) }
            store.acquire(group, 0, "node", 3.seconds)
            store.acquire(group, 1, "node", 300.milliseconds)
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 1001..3000 }) }
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 1..300 }) }
            run()
            // Bounded by the shorter of the two, 300 ms, not by the longer or the operation timeout.
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 29_001..30_000 }) }
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 1001..3000 }) }
            verify(exactly = 2) { connection.setNetworkTimeout(any(), match { it in 1..300 }) }
        }

    @Test
    fun `a call given no ttl waits for the connection at most the shortest ttl`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = gatedConnection(entered, release)
        val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
        val store = PostgresLeaseStore(source)
        store.heartbeat("service", "node", "address", 200.milliseconds, setOf("group"), "")
        val holding = async(Dispatchers.IO) { store.owners(group) }
        entered.await()
        try {
            val started = TimeSource.Monotonic.markNow()
            assertThrows<StorageUnavailableException> { withTimeout(5.seconds) { store.members("service", "") } }
            started.elapsedNow().assert().isLessThan(2.seconds)
        } finally {
            release.countDown()
            holding.await()
        }
    }

    @Test
    fun `a call with a long ttl holds the connection for its reply at most the shortest ttl`(): Unit = runBlocking {
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { networkTimeout } returns 0
        }
        val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
        val store = PostgresLeaseStore(source)
        store.acquire(group, 0, "node", 300.milliseconds)
        store.heartbeat("service", "node", "address", 30.seconds, setOf("group"), "")
        store.renew(group, listOf(0), "node", 30.seconds)
        verify(atLeast = 3) { connection.setNetworkTimeout(any(), match { it in 1..300 }) }
        verify(exactly = 0) { connection.setNetworkTimeout(any(), match { it > 300 }) }
    }

    @Test
    fun `a borrow that outlasts the call's ttl fails within it and gives the late connection back unused`(): Unit =
        runBlocking {
            val connection = mockk<Connection>(relaxed = true) { every { autoCommit } returns true }
            var lent = 0
            val source = mockk<DataSource>(relaxed = true) {
                every { getConnection() } answers {
                    // A pool the commands have taken: it lends the first one only after the call's time.
                    if (lent++ == 0) {
                        Thread.sleep(1_000)
                    }
                    connection
                }
            }
            val store = PostgresLeaseStore(source)
            val started = TimeSource.Monotonic.markNow()
            val failure = assertThrows<StorageUnavailableException> {
                store.renew(group, listOf(0), "node", 200.milliseconds)
            }
            started.elapsedNow().assert().isLessThan(800.milliseconds)
            generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLTimeoutException>().first()
            // The connection lent late goes back to the pool as it arrives, its statement never prepared.
            verify(timeout = 3_000) { connection.close() }
            verify(exactly = 0) { connection.prepareStatement(any<String>()) }
            // Nothing stayed pinned: the next call borrows again.
            store.owners(group)
            verify(exactly = 2) { source.connection }
        }

    @Test
    fun `a lease call cancelled while it waits for the connection leaves it to the operation ahead`(): Unit =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val connection = gatedConnection(entered, release)
            val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
            val store = PostgresLeaseStore(source)
            val holding = async(Dispatchers.IO) { store.owners(group) }
            entered.await()
            val waiting = async(Dispatchers.IO) { store.renew(group, listOf(0), "node", 30.seconds) }
            // Let it reach the wait for the connection, then cancel it there.
            delay(200)
            waiting.cancelAndJoin()
            release.countDown()
            holding.await()
            withTimeout(2.seconds) { store.renew(group, listOf(0), "node", 1.seconds) }.assert().isEmpty()
        }
}
