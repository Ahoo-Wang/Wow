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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ConnectionInitiationException
import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Duration

/** ClickHouse unreachable or overloaded is a storage unavailable; a statement's own timeout is its timeout. */
class ClickHouseFailuresTest {
    private fun server(code: Int) = ServerException(code, "Code: $code. DB::Exception", 500, "q-1")

    @Test
    fun `a ClickHouse that cannot be reached is unavailable`() {
        listOf(
            ConnectionInitiationException("Failed to connect", ConnectException("refused")),
            ConnectException("Server returned 503"),
            SocketTimeoutException("Read timed out"),
            UnknownHostException("clickhouse"),
            SocketException("Connection reset"),
            EOFException("Premature end of chunk coded message body"),
            IllegalStateException("The insert failed.", ConnectException("refused")),
            IllegalStateException("The read failed.", SocketException("Connection reset")),
        ).forEach { failure ->
            ClickHouseFailures.translate(failure).assert().isInstanceOf(StorageUnavailableException::class.java)
                .hasCause(failure)
        }
    }

    @Test
    fun `an overloaded server is unavailable, a failed statement stays the client's`() {
        ClickHouseFailures.UNAVAILABLE_CODES.assert().contains(225, 243, 279, 285, 369).doesNotContain(60, 241)
        ClickHouseFailures.UNAVAILABLE_CODES.forEach {
            ClickHouseFailures.translate(server(it)).assert().isInstanceOf(StorageUnavailableException::class.java)
            ClickHouseFailures.translate(ClickHouseStreamException("Code: $it. DB::Exception: failed"))
                .assert().isInstanceOf(StorageUnavailableException::class.java)
        }
        // At its capacity, too many queries or no connection free, it is busy; a lost replica, Keeper, disk or shard is not.
        ClickHouseFailures.BUSY_CODES.forEach {
            ClickHouseFailures.translate(server(it)).assert().isInstanceOf(StorageBusyException::class.java)
        }
        listOf(225, 243, 279, 285, 369).forEach {
            ClickHouseFailures.translate(server(it)).assert().isNotInstanceOf(StorageBusyException::class.java)
        }
        val notFound = server(ServerException.TABLE_NOT_FOUND)
        ClickHouseFailures.isUnavailable(notFound).assert().isFalse()
        ClickHouseFailures.translate(notFound).assert().isSameAs(notFound)
        val broken = IllegalStateException("broken")
        ClickHouseFailures.translate(broken).assert().isSameAs(broken)
        val uncodedStream = ClickHouseStreamException("unexpected response")
        ClickHouseFailures.codeOf(uncodedStream).assert().isNull()
        ClickHouseFailures.translate(uncodedStream).assert().isSameAs(uncodedStream)
        val alreadyUnavailable = StorageUnavailableException("already translated")
        ClickHouseFailures.translate(alreadyUnavailable).assert().isSameAs(alreadyUnavailable)
    }

    @Test
    fun `memory limit exceeded is unavailable only for the server's total limit`() {
        val nonTotalMessages = listOf(
            "Code: 241. DB::Exception: Memory limit (for query) exceeded: would use 1.00 GiB. (MEMORY_LIMIT_EXCEEDED)",
            "Code: 241. DB::Exception: Memory limit (for user) exceeded: would use 4.00 GiB. (MEMORY_LIMIT_EXCEEDED)",
            "Code: 241. DB::Exception: Query memory limit exceeded: would use 1.00 GiB. (MEMORY_LIMIT_EXCEEDED)",
            "Code: 241. DB::Exception: User memory limit exceeded: would use 4.00 GiB. (MEMORY_LIMIT_EXCEEDED)",
            "Code: 241. DB::Exception: Query memory limit exceeded: would use 1.00 GiB: " +
                "while executing 'FUNCTION toString(total : 0) -> toString(total) String : 1'. (MEMORY_LIMIT_EXCEEDED)",
        )
        val nonTotalFailures = nonTotalMessages.flatMap { message ->
            listOf(
                ServerException(241, message, 500, "q-limit"),
                ClickHouseStreamException(message),
            )
        } + listOf(
            ServerException(241, null, 500, "q-null"),
            IllegalStateException(
                "Memory limit (total) wrapper",
                ServerException(241, nonTotalMessages.first(), 500, "q-wrapped"),
            ),
        )

        nonTotalFailures.forEach { failure ->
            ClickHouseFailures.isUnavailable(failure).assert().isFalse()
            ClickHouseFailures.translate(failure).assert().isSameAs(failure)
        }

        val totalMessages = listOf(
            "Code: 241. DB::Exception: Memory limit (total) exceeded: would use 16.00 GiB. (MEMORY_LIMIT_EXCEEDED)",
            "Code: 241. DB::Exception: (total) memory limit exceeded: would use 16.00 GiB. (MEMORY_LIMIT_EXCEEDED)",
        )
        val totalFailures = totalMessages.flatMap { message ->
            val server = ServerException(241, message, 500, "q-total")
            listOf(
                server,
                IllegalStateException("insert failed", server),
                ClickHouseStreamException(message),
            )
        }

        totalFailures.forEach { failure ->
            ClickHouseFailures.isUnavailable(failure).assert().isTrue()
            ClickHouseFailures.translate(failure).assert()
                .isInstanceOf(StorageUnavailableException::class.java)
                .isNotInstanceOf(StorageBusyException::class.java)
                .hasCause(failure)
        }
    }

    @Test
    fun `a statement past its own max_execution_time is its timeout, not the store's`() {
        val timeout = Duration.ofSeconds(2)
        val exceeded = server(ClickHouseExecutor.TIMEOUT_EXCEEDED)
        ClickHouseFailures.translate(exceeded).assert().isSameAs(exceeded)
        ClickHouseExecutor.translate(exceeded, timeout).assert().isInstanceOf(StorageTimeoutException::class.java)
        (ClickHouseExecutor.translate(exceeded, timeout) as StorageTimeoutException).timeout.assert().isEqualTo(timeout)
        ClickHouseExecutor.translate(exceeded, null).assert().isSameAs(exceeded)
        val tooSlow = server(160)
        ClickHouseFailures.translate(tooSlow).assert().isSameAs(tooSlow)
        ClickHouseExecutor.translate(tooSlow, timeout).assert().isInstanceOf(StorageTimeoutException::class.java)
        (ClickHouseExecutor.translate(tooSlow, timeout) as StorageTimeoutException).timeout.assert().isEqualTo(timeout)
        ClickHouseExecutor.translate(tooSlow, null).assert().isSameAs(tooSlow)
        ClickHouseExecutor.translate(
            server(203),
            timeout
        ).assert().isInstanceOf(StorageUnavailableException::class.java)
    }

    @Test
    fun `the Sink's statements to an unreachable server fail as unavailable`() {
        // Nothing listens on port 1 of this host: every request is refused.
        Client.Builder().addEndpoint("http://127.0.0.1:1").setUsername("default").setPassword("").build().use {
            val statements = ClientStatements(it)
            assertThrownBy<StorageUnavailableException> { runBlocking { statements.execute("SELECT 1") } }
            assertThrownBy<StorageUnavailableException> { runBlocking { statements.snapshot("db", listOf("t")) } }
        }
    }
}
