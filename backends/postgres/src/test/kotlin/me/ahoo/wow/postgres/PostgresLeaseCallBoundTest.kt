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
            // Before any ttl, the connection's own timeout bounds it, as before.
            run()
            verify(exactly = 0) { connection.setNetworkTimeout(any(), any()) }
            store.acquire(group, 0, "node", 3.seconds)
            store.acquire(group, 1, "node", 300.milliseconds)
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 1001..3000 }) }
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 1..300 }) }
            run()
            // Bounded by the shorter of the two, 300 ms, not by the longer or the connection's own.
            verify(exactly = 1) { connection.setNetworkTimeout(any(), match { it in 1001..3000 }) }
            verify(exactly = 2) { connection.setNetworkTimeout(any(), match { it in 1..300 }) }
        }
}
