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
import com.clickhouse.client.api.ClientConfigProperties
import com.clickhouse.client.api.command.CommandResponse
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.clickhouse.query.ClickHouseStatement
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A ClickHouse that accepts TCP connections and stops answering fails both Sink statements and dataset queries within
 * their configured timeouts instead of blocking callers indefinitely, and blocking calls run on virtual threads (#7600).
 */
class ClickHouseTimeoutTest {
    private fun withSilentServer(
        onAccepted: () -> Unit = {},
        block: suspend (endpoint: String, closeSockets: () -> Unit) -> Unit,
    ) {
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val accepted = CopyOnWriteArrayList<Socket>()
        val acceptor = Executors.newVirtualThreadPerTaskExecutor()
        val closeSockets = {
            runCatching { server.close() }
            accepted.forEach { runCatching { it.close() } }
        }
        acceptor.execute {
            while (!server.isClosed) {
                runCatching { server.accept() }.onSuccess {
                    accepted += it
                    onAccepted()
                }
            }
        }
        try {
            runBlocking { block("http://127.0.0.1:${server.localPort}", closeSockets) }
        } finally {
            closeSockets()
            acceptor.close()
        }
    }

    /** Runs [call] bounded by [limitMillis]; closes sockets on overrun so a regression fails instead of hanging. */
    private suspend fun awaitFailure(
        limitMillis: Long,
        closeSockets: () -> Unit,
        call: suspend () -> Any?,
    ): Throwable {
        val finished = CompletableDeferred<Result<Any?>>()
        val job = CoroutineScope(Dispatchers.Default).launch {
            finished.complete(runCatching { call() })
        }
        val result = withTimeoutOrNull(limitMillis) { finished.await() }
        if (result == null) {
            closeSockets()
            job.cancel()
            error("Call hung past ${limitMillis}ms against a silent server.")
        }
        return checkNotNull(result.exceptionOrNull()) {
            "Expected failure against silent server, got ${result.getOrNull()}."
        }
    }

    private fun hasSocketTimeoutCause(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause.takeIf { next -> next !== it } }.any { it is SocketTimeoutException }

    @Test
    fun `a silent server fails Sink execute, insert and metadata queries at operation-timeout`() =
        withSilentServer { endpoint, closeSockets ->
            ClickHouseClients.of(mapOf("endpoint" to endpoint, "operation-timeout" to "250ms")).use { client ->
                val statements = ClientStatements(client)
                listOf<suspend () -> Any?>(
                    { statements.execute("SELECT 1") },
                    { statements.insert("`default`.`t`", "{\"id\":\"1\"}\n".toByteArray(), "tok-1") },
                    { statements.columns("default", "t") },
                    { statements.uuid("default", "t") },
                    { statements.comment("default", "t") },
                ).forEach { call ->
                    val failure = awaitFailure(5_000, closeSockets, call)
                    failure.assert().isInstanceOf(StorageUnavailableException::class.java)
                    hasSocketTimeoutCause(failure).assert().describedAs(failure.toString()).isTrue()
                }
            }
        }

    @Test
    fun `a silent server fails an unbounded dataset query at operation-timeout`() =
        withSilentServer { endpoint, closeSockets ->
            ClickHouseClients.of(mapOf("endpoint" to endpoint, "operation-timeout" to "250ms")).use { client ->
                val executor = ClickHouseExecutor(client)
                val failure = awaitFailure(5_000, closeSockets) { executor.all(ClickHouseStatement("SELECT 1")) }
                failure.assert().isInstanceOf(StorageUnavailableException::class.java)
                hasSocketTimeoutCause(failure).assert().describedAs(failure.toString()).isTrue()
            }
        }

    @Test
    fun `a silent server fails a budgeted dataset query near its budget even under the default 30s operation-timeout`() =
        withSilentServer { endpoint, closeSockets ->
            ClickHouseClients.of(mapOf("endpoint" to endpoint)).use { client ->
                val executor = ClickHouseExecutor(client)
                val failure = awaitFailure(5_000, closeSockets) {
                    executor.all(ClickHouseStatement("SELECT 1"), Duration.ofMillis(100))
                }
                failure.assert().isInstanceOf(StorageUnavailableException::class.java)
                hasSocketTimeoutCause(failure).assert().describedAs(failure.toString()).isTrue()
            }
        }

    @Test
    fun `cancelling a dataset query against a silent server completes cleanly without leaking kill exceptions`() {
        val connected = CountDownLatch(1)
        withSilentServer(onAccepted = { connected.countDown() }) { endpoint, closeSockets ->
            ClickHouseClients.of(mapOf("endpoint" to endpoint, "operation-timeout" to "250ms")).use { client ->
                val executor = ClickHouseExecutor(client, killTimeoutMillis = 250L)
                val uncaught = CopyOnWriteArrayList<Throwable>()
                val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
                val job = CoroutineScope(Dispatchers.Default + handler).launch {
                    executor.rows(ClickHouseStatement("SELECT 1")).collect()
                }
                connected.await(5, TimeUnit.SECONDS).assert().isTrue()
                val joined = withTimeoutOrNull(5_000) { job.cancelAndJoin() }
                if (joined == null) {
                    closeSockets()
                    error("Cancelled query against silent server hung past 5000ms.")
                }
                job.isCancelled.assert().isTrue()
                uncaught.assert().isEmpty()
            }
        }
    }

    @Test
    fun `Sink statements, dataset queries and KILL QUERY run on virtual threads by default`(): Unit = runBlocking {
        val sinkOnVirtual = AtomicBoolean(false)
        val queryOnVirtual = AtomicBoolean(false)
        val killOnVirtual = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val command = mockk<CommandResponse>(relaxed = true)
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream("{\"id\":1}\n".toByteArray())
        }
        val client = mockk<Client> {
            every { execute(any<String>()) } answers {
                sinkOnVirtual.set(Thread.currentThread().isVirtual)
                CompletableFuture.completedFuture(command)
            }
            every {
                query(match<String> { !it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                queryOnVirtual.set(Thread.currentThread().isVirtual)
                if (firstArg<String>() == "SELECT slow()") {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                CompletableFuture.completedFuture(response)
            }
            every {
                query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                killOnVirtual.set(Thread.currentThread().isVirtual)
                release.countDown()
                CompletableFuture.completedFuture(mockk(relaxed = true))
            }
        }
        ClientStatements(client).execute("SELECT 1")
        ClickHouseExecutor(client).all(ClickHouseStatement("SELECT 1"))
        val cancelled = launch(Dispatchers.Default) {
            ClickHouseExecutor(client).rows(ClickHouseStatement("SELECT slow()")).collect()
        }
        try {
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            cancelled.cancelAndJoin()
        } finally {
            release.countDown()
        }
        sinkOnVirtual.get().assert().isTrue()
        queryOnVirtual.get().assert().isTrue()
        killOnVirtual.get().assert().isTrue()
    }

    @Test
    fun `per-query networkTimeoutMillis should stay one second past max_execution_time and cap within Int millis`() {
        ClickHouseExecutor.networkTimeoutMillis(null).assert().isNull()
        ClickHouseExecutor.networkTimeoutMillis(Duration.ofMillis(10)).assert().isEqualTo(2_000L)
        ClickHouseExecutor.networkTimeoutMillis(Duration.ofSeconds(3)).assert().isEqualTo(4_000L)
        ClickHouseExecutor.networkTimeoutMillis(Duration.ofDays(365))
            .assert().isEqualTo((Int.MAX_VALUE.toLong() / 1_000L) * 1_000L)
    }

    @Test
    fun `dataset bindings should pass client socket_timeout capped at 5s to KILL QUERY`(): Unit = runBlocking {
        listOf(
            mapOf(ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key to "250") to 250L,
            mapOf(ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key to "30000") to 5_000L,
            mapOf(ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key to "0") to 5_000L,
            emptyMap<String, String>() to 5_000L,
        ).forEach { (config, expectedKillTimeout) ->
            observedKillTimeout(config).assert().describedAs(config.toString()).isEqualTo(expectedKillTimeout)
        }
    }

    private suspend fun observedKillTimeout(config: Map<String, String>): Long {
        val dataset = QueryDataset.of(AggregateType("tck", "orders")) {
            tenant("tenant_id")
            field("tenant_id") { types(QueryValueType.STRING) }
            storage(WowJson.mapper.readTree("""{"table":"orders"}""") as ObjectNode)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val observed = AtomicLong(-1L)
        val client = mockk<Client> {
            every { configuration } returns config
            every {
                query(match<String> { !it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                responseOf("{\"engine\":\"MergeTree\"}\n")
            }
            every {
                query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                observed.set(thirdArg<QuerySettings>().networkTimeout)
                release.countDown()
                CompletableFuture.completedFuture(mockk(relaxed = true))
            }
        }
        val binding = checkNotNull(ClickHouseDatasetBindings(client).binding(dataset))
        val job = CoroutineScope(Dispatchers.Default).launch { binding.storage.facts(mockk()) }
        try {
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            job.cancelAndJoin()
        } finally {
            release.countDown()
        }
        return observed.get()
    }

    private fun responseOf(body: String): CompletableFuture<QueryResponse> = CompletableFuture.completedFuture(
        mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(body.toByteArray())
        },
    )
}
