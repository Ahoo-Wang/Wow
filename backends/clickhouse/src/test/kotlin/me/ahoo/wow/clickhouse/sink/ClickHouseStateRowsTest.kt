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

package me.ahoo.wow.clickhouse.sink

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.InputStream
import java.net.InetSocketAddress
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/**
 * How [ClientStatements.stateRows] streams: a row is handed over as it arrives, and however the read ends (every row
 * taken, stopped early, failed or cancelled), its response is closed and the client serves the next call.
 */
class ClickHouseStateRowsTest {
    private val refs = listOf(ORDER.ref("tenant-1", "o-1"), ORDER.ref("tenant-1", "o-2"))

    /** Answers rows without end, so that only a read that stops by itself returns. */
    private class EndlessRows : InputStream() {
        private var line = ByteArray(0)
        private var index = 0
        private var number = 0

        override fun read(): Int {
            if (index >= line.size) {
                line = "{\"n\":${++number}}\n".toByteArray(Charsets.UTF_8)
                index = 0
            }
            return line[index++].toInt() and 0xFF
        }
    }

    private fun responseOf(body: InputStream): QueryResponse = mockk(relaxed = true) {
        every { inputStream } returns body
    }

    private fun clientOf(response: QueryResponse): Client = clientOf(listOf(response))

    private fun clientOf(responses: List<QueryResponse>): Client = mockk {
        every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returnsMany
            responses.map { CompletableFuture.completedFuture(it) }
    }

    @Test
    fun `a read stopped early should take no row after and close its response once`(): Unit = runBlocking {
        val response = responseOf(EndlessRows())
        val taken = mutableListOf<Int>()
        ClientStatements(clientOf(response)).stateRows("default", "shop__order__state", refs) { row ->
            taken += row.get("n").intValue()
            taken.size < 2
        }.assert().isFalse()
        taken.assert().containsExactly(1, 2)
        verify(exactly = 1) { response.close() }
    }

    @Test
    fun `refs beyond one statement should be read by several until one is stopped`(): Unit = runBlocking {
        fun rows() = responseOf("{\"n\":1}\n{\"n\":2}\n".byteInputStream())
        val many = (0..ClientStatements.STATE_READ_BATCH * 2).map { ORDER.ref("tenant-1", "o-$it") }

        val whole = listOf(rows(), rows(), rows())
        var taken = 0
        ClientStatements(clientOf(whole)).stateRows("default", "shop__order__state", many) {
            taken++
            true
        }.assert().isTrue()
        taken.assert().isEqualTo(6)
        whole.forEach { verify(exactly = 1) { it.close() } }

        val stopped = clientOf(listOf(rows(), rows(), rows()))
        taken = 0
        ClientStatements(stopped).stateRows("default", "shop__order__state", many) { ++taken < 3 }.assert().isFalse()
        taken.assert().isEqualTo(3)
        verify(exactly = 2) { stopped.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) }
    }

    @Test
    fun `no refs should be read whole without a statement`(): Unit = runBlocking {
        val client = mockk<Client>()
        ClientStatements(client).stateRows("default", "shop__order__state", emptyList()) { false }.assert().isTrue()
        verify(exactly = 0) { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) }
    }

    @Test
    fun `a failure or a cancellation of what takes the rows should pass as it is and close the response`(): Unit =
        runBlocking {
            listOf(IllegalStateException("no"), CancellationException("stop")).forEach { failure ->
                val response = responseOf(EndlessRows())
                val statements = ClientStatements(clientOf(response), Dispatchers.Unconfined)
                val thrown = assertThrows<IllegalStateException> {
                    statements.stateRows("default", "shop__order__state", refs) { throw failure }
                }
                thrown.message.assert().isEqualTo(failure.message)
                (thrown is CancellationException).assert().isEqualTo(failure is CancellationException)
                verify(exactly = 1) { response.close() }
            }
        }

    @Test
    fun `a read whose caller was cancelled should stop at the next row and close its response`(): Unit = runBlocking {
        val response = responseOf(EndlessRows())
        val reading = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            ClientStatements(clientOf(response)).stateRows("default", "shop__order__state", refs) {
                reading.complete(Unit)
                true
            }
        }
        reading.await()
        withTimeout(10_000) { job.cancelAndJoin() }
        verify(exactly = 1) { response.close() }
    }

    /** Over real HTTP, with one connection in the pool: a response closed early that kept it would starve the next. */
    @Test
    fun `reads stopped early should give the client's only connection back`(): Unit = runBlocking {
        val row = "{\"n\":1,\"state\":\"${"x".repeat(4_096)}\"}\n".toByteArray(Charsets.UTF_8)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readAllBytes() }
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { body -> repeat(ROWS) { body.write(row) } }
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            Client.Builder()
                .addEndpoint("http://127.0.0.1:${server.address.port}")
                .setUsername("default")
                .setPassword("")
                .compressServerResponse(false)
                .setMaxConnections(1)
                .setConnectionRequestTimeout(2, ChronoUnit.SECONDS)
                .setMaxRetries(0)
                .build()
                .use { client ->
                    val statements = ClientStatements(client)
                    repeat(3) {
                        statements.stateRows("default", "shop__order__state", refs) { false }.assert().isFalse()
                    }
                    var taken = 0
                    statements.stateRows("default", "shop__order__state", refs) {
                        taken++
                        true
                    }.assert().isTrue()
                    taken.assert().isEqualTo(ROWS)
                }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `code 369 should surface dropped table from zero-row probe and keep genuine stale replica errors`(): Unit =
        runBlocking {
            val stale = ServerException(369, "Code: 369. ALL_REPLICAS_ARE_STALE", 500, "q-stale")
            val missing = ServerException(
                60,
                "Code: 60. Table default.shop__order__state_local does not exist",
                404,
                "q-missing",
            )
            val network = ServerException(210, "Code: 210. NETWORK_ERROR", 500, "q-net")

            val droppedClient = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returnsMany listOf(
                    CompletableFuture.failedFuture(stale),
                    CompletableFuture.failedFuture(missing),
                )
            }
            val missingErr = assertThrows<ServerException> {
                ClientStatements(droppedClient).stateRows("default", "shop__order__state", refs) { true }
            }
            ClickHouseFailures.codeOf(missingErr).assert().isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)

            val staleClient = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returnsMany listOf(
                    CompletableFuture.failedFuture(stale),
                    CompletableFuture.completedFuture(responseOf("".byteInputStream())),
                )
            }
            val staleErr = assertThrows<StorageUnavailableException> {
                ClientStatements(staleClient).newestStateRow("default", "shop__order__state", null)
            }
            ClickHouseFailures.codeOf(staleErr).assert().isEqualTo(ClickHouseFailures.ALL_REPLICAS_ARE_STALE_CODE)

            val transientClient = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returnsMany listOf(
                    CompletableFuture.failedFuture(stale),
                    CompletableFuture.failedFuture(network),
                )
            }
            val transientErr = assertThrows<StorageUnavailableException> {
                ClientStatements(transientClient).stateRows("default", "shop__order__state", refs) { true }
            }
            ClickHouseFailures.codeOf(transientErr).assert().isEqualTo(ClickHouseFailures.ALL_REPLICAS_ARE_STALE_CODE)
        }

    private companion object {
        /** Rows of 4 KiB, more than the sockets buffer: the server still sends when a read stops at the first. */
        const val ROWS = 1_000
    }
}
