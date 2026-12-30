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
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.temporal.ChronoUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Verifies [ClientStatements.insert] streams `JSONEachRow` payloads directly over HTTP via `DataStreamWriter`,
 * carries every expected ClickHouse insert setting, and propagates server and transport errors cleanly.
 */
class ClickHouseStatementsStreamingTest {
    private data class CapturedInsert(val query: String, val body: String)

    @Test
    fun `ClientStatements should stream byte-bounded JSONEachRow inserts directly over HTTP`(): Unit = runBlocking {
        val captured = CopyOnWriteArrayList<CapturedInsert>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val query = exchange.requestURI.rawQuery.orEmpty()
            val body = exchange.requestBody.use { it.readAllBytes().toString(Charsets.UTF_8) }
            if ("insert_deduplication_token=" in query) captured += CapturedInsert(query, body)
            exchange.responseHeaders.add("X-ClickHouse-Summary", """{"written_rows":"1"}""")
            exchange.sendResponseHeaders(200, 0)
            // `EXISTS TABLE` always answers a row; no table is listed or there.
            val answer = if ("EXISTS TABLE" in body) """{"result":0}""" + "\n" else ""
            exchange.responseBody.use { it.write(answer.toByteArray(Charsets.UTF_8)) }
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            val endpoint = "http://127.0.0.1:${server.address.port}"
            Client.Builder()
                .addEndpoint(endpoint)
                .setUsername("default")
                .setPassword("")
                .compressClientRequest(false)
                .compressServerResponse(false)
                .build()
                .use { client ->
                    val statements = ClientStatements(client)
                    val wide = """{"status":"CREATED","note":"中文\"escaped\"${"a".repeat(300)}","quantity":1}"""
                    val r1 = SinkFixtures.recordOf(version = 1, state = wide)
                    val r2 = SinkFixtures.recordOf(version = 2, state = wide)
                    val r3 = SinkFixtures.recordOf(version = 3, state = wide)
                    val limit = (ClickHouseRows.rowBytes(r1) + ClickHouseRows.rowBytes(r2)).toInt()
                    val schema = ClickHouseSinks(
                        statements,
                        SinkFixtures.MANIFEST,
                        ClickHouseSinkOptions(ddl = Ddl.NONE),
                    ).schemaOf(SinkFixtures.ORDER)
                    val sink = ClickHouseSink(
                        schema = schema,
                        statements = statements,
                        ddl = Ddl.NONE,
                        batchSize = 100,
                        maxBatchBytes = limit,
                    )

                    sink.write(listOf(r1, r2, r3))

                    captured.size.assert().isEqualTo(2)
                    captured[0].body.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r1, r2)).toString(Charsets.UTF_8))
                    captured[1].body.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r3)).toString(Charsets.UTF_8))
                    captured[0].query.assert()
                        .contains("insert_deduplication_token=")
                        .contains("${ClientStatements.DEDUPLICATE_VIEWS}=1")
                        .contains("${ClientStatements.INSERT_DISTRIBUTED_SYNC}=1")
                        .contains("${ClientStatements.WAIT_FOR_ASYNC_INSERT}=1")
                        .contains("${ClientStatements.MAX_PARTITIONS}=0")
                        .contains("${ClientStatements.SKIP_UNKNOWN_FIELDS}=0")
                        .contains("${ClientStatements.IGNORE_UNKNOWN_TUPLE_KEYS}=0")
                }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ClientStatements should propagate HTTP server errors cleanly`(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readAllBytes() }
            val error = "Code: 117. DB::Exception: Unknown field found while parsing JSONEachRow format."
            val bytes = error.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("X-ClickHouse-Exception-Code", "117")
            exchange.sendResponseHeaders(500, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            Client.Builder()
                .addEndpoint("http://127.0.0.1:${server.address.port}")
                .setUsername("default")
                .setPassword("")
                .compressClientRequest(false)
                .compressServerResponse(false)
                .setMaxRetries(0)
                .build()
                .use { client ->
                    val statements = ClientStatements(client)
                    val failure = assertThrows<ServerException> {
                        statements.insert("`default`.`t`", "tok-1") { output ->
                            ClickHouseRows.writeBody(listOf(SinkFixtures.recordOf()), output)
                        }
                    }
                    failure.code.assert().isEqualTo(117)
                }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ClientStatements should propagate streaming writer failures cleanly without hanging`(): Unit = runBlocking {
        ServerSocket(0).use { socket ->
            val accept = Thread.ofVirtual().start {
                runCatching {
                    socket.accept().use { conn ->
                        conn.getInputStream().read()
                    }
                }
            }
            try {
                Client.Builder()
                    .addEndpoint("http://127.0.0.1:${socket.localPort}")
                    .setUsername("default")
                    .setPassword("")
                    .compressClientRequest(false)
                    .setMaxRetries(0)
                    .setSocketTimeout(2, ChronoUnit.SECONDS)
                    .build()
                    .use { client ->
                        val statements = ClientStatements(client)
                        val failure = runCatching {
                            statements.insert("`default`.`t`", "tok-2") { _ ->
                                throw IOException("writer boom")
                            }
                        }.exceptionOrNull()
                        failure.assert().isNotNull()
                        (failure is StorageUnavailableException || failure is RuntimeException || failure is IOException)
                            .assert().isTrue()
                    }
            } finally {
                accept.interrupt()
            }
        }
    }
}
