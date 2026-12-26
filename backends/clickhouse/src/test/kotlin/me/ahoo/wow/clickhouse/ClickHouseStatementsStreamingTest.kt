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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.clickhouse.query.ClickHouseStatement
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.Executors

/**
 * End-to-end streaming error tests through real `client-v2` HTTP parsing against a local TCP server that sends a
 * chunked response with a data row followed by a ClickHouse `__exception__` frame and an intentionally aborted chunked
 * body (matching ClickHouse HTTP handler behavior on mid-stream exceptions).
 */
class ClickHouseStatementsStreamingTest {
    private fun withChunkedServer(
        chunks: List<String>,
        terminateCleanly: Boolean = false,
        block: suspend (endpoint: String) -> Unit,
    ) {
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val acceptor = executor.submit {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute {
                    socket.use { client ->
                        drainHttpRequest(BufferedInputStream(client.getInputStream()))
                        val out = client.getOutputStream()
                        out.write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/x-ndjson; charset=UTF-8\r\n" +
                                    "Transfer-Encoding: chunked\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII),
                        )
                        chunks.forEach { chunk ->
                            val bytes = chunk.toByteArray(Charsets.UTF_8)
                            out.write("${bytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.write("\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                        }
                        if (terminateCleanly) {
                            out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                        }
                    }
                }
            }
        }
        try {
            runBlocking { block("http://127.0.0.1:${server.localPort}") }
        } finally {
            runCatching { server.close() }
            acceptor.cancel(true)
            executor.close()
        }
    }

    private fun drainHttpRequest(input: BufferedInputStream) {
        val headers = StringBuilder()
        var contentLength = 0
        while (true) {
            val b = input.read()
            if (b < 0) return
            headers.append(b.toChar())
            if (headers.endsWith("\r\n\r\n")) break
        }
        headers.toString().lineSequence().forEach { line ->
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        var remaining = contentLength
        val scratch = ByteArray(1024)
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(scratch.size, remaining))
            if (read < 0) break
            remaining -= read
        }
    }

    private fun plainClient(endpoint: String): Client = Client.Builder()
        .addEndpoint(endpoint)
        .setUsername("default")
        .setPassword("")
        .compressServerResponse(false)
        .setSocketTimeout(5_000)
        .build()

    @Test
    fun `mid-stream timeout exception followed by aborted chunk survives client-v2 as StorageTimeoutException`() {
        val frame = "__exception__\r\nCode: 159. DB::Exception: Timeout exceeded: elapsed 1.001 seconds, " +
            "maximum: 1. (TIMEOUT_EXCEEDED) (version 25.3.14.14 (official build))\r\n__exception__\r\n"
        withChunkedServer(
            chunks = listOf("{\"id\":\"1\"}\n", frame),
            terminateCleanly = false,
        ) { endpoint ->
            plainClient(endpoint).use { client ->
                val executor = ClickHouseExecutor(client)
                val timeout = Duration.ofSeconds(1)
                val failure = assertThrows<StorageTimeoutException> {
                    runBlocking { executor.all(ClickHouseStatement("SELECT id"), timeout) }
                }
                failure.timeout.assert().isEqualTo(timeout)
                ClickHouseFailures.codeOf(failure).assert().isEqualTo(159)
            }
        }
    }

    @Test
    fun `mid-stream busy exception on stateRows survives client-v2 as StorageBusyException`() {
        val frame = "\r\n__exception__\r\n9a7b6c5d4e3f2a1b\r\n" +
            "Code: 202. DB::Exception: Too many simultaneous queries. (TOO_MANY_SIMULTANEOUS_QUERIES)\n" +
            "88 9a7b6c5d4e3f2a1b\r\n__exception__\r\n"
        withChunkedServer(
            chunks = listOf("{\"tenant_id\":\"t1\",\"aggregate_id\":\"o1\",\"version\":1}\n", frame),
            terminateCleanly = false,
        ) { endpoint ->
            plainClient(endpoint).use { client ->
                val statements = ClientStatements(client)
                val ref = AggregateType("shop", "order").ref("t1", "o1")
                val failure = assertThrows<StorageBusyException> {
                    runBlocking { statements.stateRows("default", "shop__order__state", listOf(ref)) { true } }
                }
                ClickHouseFailures.codeOf(failure).assert().isEqualTo(202)
            }
        }
    }

    @Test
    fun `aborted chunked body without exception frame classifies as StorageUnavailableException`() {
        withChunkedServer(
            chunks = listOf("{\"id\":\"1\"}\n{\"id\":\"secret-half"),
            terminateCleanly = false,
        ) { endpoint ->
            plainClient(endpoint).use { client ->
                val executor = ClickHouseExecutor(client)
                val failure = assertThrows<StorageUnavailableException> {
                    runBlocking { executor.all(ClickHouseStatement("SELECT id")) }
                }
                ClickHouseFailures.codeOf(failure).assert().isNull()
                failure.message.orEmpty().assert().doesNotContain("secret-half")
                failure.cause?.message.orEmpty().assert().doesNotContain("secret-half")
            }
        }
    }
}
