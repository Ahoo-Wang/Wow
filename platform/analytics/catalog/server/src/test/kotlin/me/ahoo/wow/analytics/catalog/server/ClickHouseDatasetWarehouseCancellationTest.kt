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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.ClickHouseException
import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ClientException
import com.clickhouse.client.api.ConnectionInitiationException
import com.clickhouse.client.api.DataTransferException
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.command.CommandResponse
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouseException
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.clickhouse.ClickHouseJsonRows
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ClickHouseDatasetWarehouseCancellationTest {
    @OptIn(WowSpi::class)
    @Test
    fun `no-verdict and unavailable warehouse failures throw StorageUnavailableException while 60 and 497 stay verdicts`():
        Unit = runBlocking {
        val client = mockk<Client>()
        val warehouse = ClickHouseDatasetWarehouse(client)
        val artifact = governedArtifact()

        val noVerdictCodes = listOf(159, 160, 164, 201, 236, 241, 394, 425, 439, 452, 473, 516, 745)
        val noVerdictFailures = noVerdictCodes.map { code ->
            ServerException(code, "Code: $code. DB::Exception: transient", 500, "q-$code")
        } + listOf(
            ServerException(202, "Code: 202. DB::Exception: too many queries", 500, "q-202"),
            ConnectException("Connection refused"),
            DataTransferException("Connection reset", SocketException("Connection reset")),
            EOFException("Premature end of chunk coded message body"),
        )

        noVerdictFailures.forEach { failure ->
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } returns CompletableFuture<QueryResponse>().apply { completeExceptionally(failure) }
            every {
                client.execute(any<String>())
            } returns CompletableFuture<CommandResponse>().apply { completeExceptionally(failure) }

            assertThrows<StorageUnavailableException> { runBlocking { warehouse.describe("SELECT 1") } }
            assertThrows<StorageUnavailableException> { runBlocking { warehouse.create(artifact) } }
            assertThrows<StorageUnavailableException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }
        }

        listOf(60, 497).forEach { code ->
            val verdict = ServerException(code, "Code: $code. DB::Exception: verdict", 500, "q-$code")
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } returns CompletableFuture<QueryResponse>().apply { completeExceptionally(verdict) }
            every {
                client.execute(any<String>())
            } returns CompletableFuture<CommandResponse>().apply { completeExceptionally(verdict) }

            warehouse.describe("SELECT 1").assert().isEqualTo(Described.Refused(checkNotNull(verdict.message)))
            assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
            assertThrows<DatasetWarehouseException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }
        }
    }

    @OptIn(WowSpi::class)
    @Test
    fun `mid-stream SocketException and EOFException during describe or create throw StorageUnavailableException`():
        Unit = runBlocking {
        val client = mockk<Client>()
        val warehouse = ClickHouseDatasetWarehouse(client)
        val artifact = governedArtifact()
        every { client.execute(any<String>()) } answers {
            CompletableFuture.completedFuture(mockk<CommandResponse>(relaxed = true))
        }
        listOf(
            SocketException("Connection reset"),
            EOFException("Premature end of chunk coded message body"),
        ).forEach { streamFailure ->
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                val broken = object : InputStream() {
                    override fun read(): Int = throw streamFailure
                }
                val response = mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } returns broken
                }
                CompletableFuture.completedFuture(response)
            }
            assertThrows<StorageUnavailableException> { runBlocking { warehouse.describe("SELECT 1") } }
            assertThrows<StorageUnavailableException> { runBlocking { warehouse.create(artifact) } }
        }
    }

    @OptIn(WowSpi::class)
    @Test
    fun `warehouse call timeout maps to StorageUnavailableException while outer cancellation rethrows CancellationException`():
        Unit = runBlocking {
        val client = mockk<Client>()
        every {
            client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
        } answers { CompletableFuture() }
        every { client.execute(any<String>()) } answers { CompletableFuture() }

        val shortTimeout = ClickHouseDatasetWarehouse(client, callTimeout = 50.milliseconds)
        assertThrows<StorageUnavailableException> { runBlocking { shortTimeout.describe("SELECT 1") } }
        assertThrows<StorageUnavailableException> { runBlocking { shortTimeout.create(governedArtifact()) } }
        assertThrows<StorageUnavailableException> {
            runBlocking { shortTimeout.drop("wow_datasets", listOf("ds_orders_v1")) }
        }

        val longTimeout = ClickHouseDatasetWarehouse(client, callTimeout = 10.seconds)
        val started = CompletableDeferred<Unit>()
        every { client.execute(any<String>()) } answers {
            started.complete(Unit)
            CompletableFuture()
        }
        var caught: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                longTimeout.drop("wow_datasets", listOf("ds_orders_v1"))
            } catch (cancelled: CancellationException) {
                caught = cancelled
                throw cancelled
            }
        }
        started.await()
        job.cancelAndJoin()
        caught.assert().isInstanceOf(CancellationException::class.java)
    }

    @OptIn(WowSpi::class)
    @Test
    fun `synchronous blocking query or execute interrupts promptly on timeout`(): Unit = runBlocking {
        val queryInterrupted = CountDownLatch(1)
        val executeInterrupted = CountDownLatch(1)
        val client = mockk<Client>()
        every {
            client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
        } answers {
            try {
                CountDownLatch(1).await()
            } catch (interrupted: InterruptedException) {
                queryInterrupted.countDown()
                throw interrupted
            }
            CompletableFuture()
        }
        every { client.execute(any<String>()) } answers {
            try {
                CountDownLatch(1).await()
            } catch (interrupted: InterruptedException) {
                executeInterrupted.countDown()
                throw interrupted
            }
            CompletableFuture()
        }

        val shortTimeout = ClickHouseDatasetWarehouse(client, callTimeout = 50.milliseconds)
        assertThrows<StorageUnavailableException> { runBlocking { shortTimeout.describe("SELECT 1") } }
        queryInterrupted.await(2, TimeUnit.SECONDS).assert().isTrue()

        assertThrows<StorageUnavailableException> {
            runBlocking { shortTimeout.drop("wow_datasets", listOf("ds_orders_v1")) }
        }
        executeInterrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
    }

    @OptIn(WowSpi::class)
    @Test
    fun `outer cancellation interrupts synchronous blocking query and rethrows CancellationException`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            val started = CompletableDeferred<Unit>()
            val cancelInterrupted = CountDownLatch(1)
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                started.complete(Unit)
                try {
                    CountDownLatch(1).await()
                } catch (interrupted: InterruptedException) {
                    cancelInterrupted.countDown()
                    throw interrupted
                }
                CompletableFuture()
            }
            var caught: Throwable? = null
            val longTimeout = ClickHouseDatasetWarehouse(client, callTimeout = 10.seconds)
            val job = launch(Dispatchers.Default) {
                try {
                    longTimeout.describe("SELECT 1")
                } catch (cancelled: CancellationException) {
                    caught = cancelled
                    throw cancelled
                }
            }
            started.await()
            job.cancelAndJoin()
            cancelInterrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
            caught.assert().isInstanceOf(CancellationException::class.java)
        }

    @OptIn(WowSpi::class)
    @Test
    fun `create shares a single per-operation timeout across its sequential calls`(): Unit = runBlocking {
        val client = mockk<Client>()
        every { client.execute(any<String>()) } answers {
            Thread.sleep(40)
            CompletableFuture.completedFuture(mockk<CommandResponse>(relaxed = true))
        }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            Thread.sleep(40)
            columnsResponse("id" to "String")
        }
        val warehouse = ClickHouseDatasetWarehouse(client, callTimeout = 90.milliseconds)
        assertThrows<StorageUnavailableException> { runBlocking { warehouse.create(governedArtifact()) } }
    }

    @Test
    fun `describe propagates CancellationException and gives verdict warehouse errors as refusals`(): Unit = runBlocking {
        val client = mockk<Client>()
        val cancelled = CompletableFuture<QueryResponse>().apply { cancel(true) }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns cancelled

        val warehouse = ClickHouseDatasetWarehouse(client)
        assertThrows<CancellationException> {
            runBlocking { warehouse.describe("SELECT 1") }
        }

        val verdict = ServerException(62, "Code: 62. DB::Exception: Syntax error", 400, "q-62")
        val failed = CompletableFuture<QueryResponse>().apply { completeExceptionally(verdict) }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns failed
        warehouse.describe("SELECT 1").assert().isEqualTo(Described.Refused(checkNotNull(verdict.message)))
    }

    @Test
    fun `drop propagates CancellationException and wraps the server's refusals in DatasetWarehouseException`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            val cancelled = CompletableFuture<CommandResponse>().apply { cancel(true) }
            every { client.execute(any<String>()) } returns cancelled

            val warehouse = ClickHouseDatasetWarehouse(client)
            assertThrows<CancellationException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }

            val failed = CompletableFuture<CommandResponse>().apply {
                completeExceptionally(ServerException(497, "Code: 497. DB::Exception: permission denied", 403, "q-497"))
            }
            every { client.execute(any<String>()) } returns failed
            assertThrows<DatasetWarehouseException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }.message.assert().contains("permission denied")
        }

    @OptIn(WowSpi::class)
    @Test
    fun `a refused connection is an outage, not a refusal of the view`(): Unit = runBlocking {
        val client = mockk<Client>()
        val warehouse = ClickHouseDatasetWarehouse(client)
        val refused = ConnectException("Connection refused")
        // As the client raises it: thrown by the call itself, or given by its future.
        val failures = listOf(ConnectionInitiationException("Failed to connect", refused), refused)
        failures.forEach { failure ->
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } throws failure
            every { client.execute(any<String>()) } returns
                CompletableFuture<CommandResponse>().apply { completeExceptionally(failure) }

            assertThrows<StorageUnavailableException> { runBlocking { warehouse.describe("SELECT 1") } }
            assertThrows<StorageUnavailableException> { runBlocking { warehouse.create(governedArtifact()) } }
            assertThrows<StorageUnavailableException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }
        }
    }

    @Test
    fun `a failure the server gave no code goes on as it came`(): Unit = runBlocking {
        val client = mockk<Client>()
        val warehouse = ClickHouseDatasetWarehouse(client)
        listOf(
            ClientException("Unexpected result status 429"),
            // What the client makes of an HTTP error without ClickHouse's code, a proxy's say.
            ServerException(ServerException.CODE_UNKNOWN, "<html>Not Found</html> (transport error: 404)", 404, ""),
        ).forEach { failure ->
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } returns CompletableFuture<QueryResponse>().apply { completeExceptionally(failure) }
            every {
                client.execute(any<String>())
            } returns CompletableFuture<CommandResponse>().apply { completeExceptionally(failure) }

            listOf<suspend () -> Any?>(
                { warehouse.describe("SELECT 1") },
                { warehouse.create(governedArtifact()) },
                { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) },
            ).forEach { call ->
                assertThrows<ClickHouseException> { runBlocking { call() } }.assert()
                    .isInstanceOf(failure.javaClass)
                    .hasMessage(failure.message)
            }
        }
    }

    @OptIn(WowSpi::class)
    @Test
    fun `describe takes an empty or truncated header for an outage and parses a two-line header`(): Unit = runBlocking {
        fun responseOf(body: String): CompletableFuture<QueryResponse> {
            val response = mockk<QueryResponse>(relaxed = true)
            every { response.inputStream } returns ByteArrayInputStream(body.toByteArray())
            return CompletableFuture.completedFuture(response)
        }

        val client = mockk<Client>()
        val warehouse = ClickHouseDatasetWarehouse(client)

        // No body, the names alone, fewer types than names: the server refused nothing.
        listOf(
            "",
            """["id"]""" + "\n",
            """["id","amount"]""" + "\n" + """["String"]""" + "\n",
        ).forEach { truncated ->
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } returns responseOf(truncated)
            assertThrows<StorageUnavailableException> { runBlocking { warehouse.describe("SELECT 1") } }
        }

        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
            responseOf("""["id","amount"]""" + "\n" + """["String","Decimal(18, 2)"]""" + "\n")
        warehouse.describe("SELECT 1").assert().isEqualTo(
            Described.Columns(listOf(SourceColumn("id", "String"), SourceColumn("amount", "Decimal(18, 2)"))),
        )
    }

    @Test
    fun `ClickHouseWarehouseCatalog closes late QueryResponse when awaiting coroutine is cancelled`(): Unit =
        runBlocking {
            val executor = Executors.newSingleThreadExecutor()
            try {
                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val delivered = CountDownLatch(1)
                val closed = AtomicBoolean(false)
                val response = mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                    every { close() } answers { closed.set(true) }
                }
                val client = mockk<Client>()
                every {
                    client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
                } answers {
                    CompletableFuture.supplyAsync(
                        {
                            started.complete(Unit)
                            release.await(5, TimeUnit.SECONDS)
                            response.also { delivered.countDown() }
                        },
                        executor,
                    )
                }

                val catalog = ClickHouseWarehouseCatalog(client, "default", listOf("analytics"))
                val job = launch(Dispatchers.Default) { catalog.watchSnapshot() }
                started.await()
                job.cancelAndJoin()
                release.countDown()
                delivered.await(5, TimeUnit.SECONDS).assert().isTrue()
                executor.shutdown()
                executor.awaitTermination(5, TimeUnit.SECONDS).assert().isTrue()

                closed.get().assert()
                    .describedAs("late QueryResponse from ClickHouseWarehouseCatalog must be closed after cancellation")
                    .isTrue()
                verify(exactly = 1) { response.close() }
            } finally {
                executor.shutdownNow()
            }
        }

    @Test
    fun `ClickHouseDatasetWarehouse closes late QueryResponse when awaiting coroutine is cancelled`(): Unit =
        runBlocking {
            val executor = Executors.newSingleThreadExecutor()
            try {
                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val delivered = CountDownLatch(1)
                val closed = AtomicBoolean(false)
                val response = mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                    every { close() } answers { closed.set(true) }
                }
                val client = mockk<Client>()
                every {
                    client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
                } answers {
                    CompletableFuture.supplyAsync(
                        {
                            started.complete(Unit)
                            release.await(5, TimeUnit.SECONDS)
                            response.also { delivered.countDown() }
                        },
                        executor,
                    )
                }

                val warehouse = ClickHouseDatasetWarehouse(client)
                val describeJob = launch(Dispatchers.Default) { warehouse.describe("SELECT 1") }
                started.await()
                describeJob.cancelAndJoin()
                release.countDown()
                delivered.await(5, TimeUnit.SECONDS).assert().isTrue()
                executor.shutdown()
                executor.awaitTermination(5, TimeUnit.SECONDS).assert().isTrue()

                closed.get().assert()
                    .describedAs("late QueryResponse from ClickHouseDatasetWarehouse must be closed after cancellation")
                    .isTrue()
                verify(exactly = 1) { response.close() }
            } finally {
                executor.shutdownNow()
            }
        }

    @Test
    fun `ClickHouseDatasetWarehouse closes late CommandResponse when awaiting coroutine is cancelled`(): Unit =
        runBlocking {
            val executor = Executors.newSingleThreadExecutor()
            try {
                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val delivered = CountDownLatch(1)
                val closed = AtomicBoolean(false)
                val response = mockk<CommandResponse>(relaxed = true) {
                    every { close() } answers { closed.set(true) }
                }
                val client = mockk<Client>()
                every { client.execute(any<String>()) } answers {
                    CompletableFuture.supplyAsync(
                        {
                            started.complete(Unit)
                            release.await(5, TimeUnit.SECONDS)
                            response.also { delivered.countDown() }
                        },
                        executor,
                    )
                }

                val warehouse = ClickHouseDatasetWarehouse(client)
                val dropJob = launch(Dispatchers.Default) { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
                started.await()
                dropJob.cancelAndJoin()
                release.countDown()
                delivered.await(5, TimeUnit.SECONDS).assert().isTrue()
                executor.shutdown()
                executor.awaitTermination(5, TimeUnit.SECONDS).assert().isTrue()

                closed.get().assert()
                    .describedAs(
                        "late CommandResponse from ClickHouseDatasetWarehouse must be closed after cancellation",
                    )
                    .isTrue()
                verify(exactly = 1) { response.close() }
            } finally {
                executor.shutdownNow()
            }
        }

    @OptIn(InternalWowApi::class)
    @Test
    fun `awaitResponse closes late response silently on close failure and unwraps CompletionException`(): Unit =
        runBlocking {
            val asked = CompletableDeferred<Unit>()
            val pending = CompletableFuture<CommandResponse>()
            val late = mockk<CommandResponse> {
                every { close() } throws IllegalStateException("close failed")
            }
            val client = mockk<Client>()
            every { client.execute(any<String>()) } answers {
                asked.complete(Unit)
                pending
            }
            val reported = CopyOnWriteArrayList<Throwable>()
            val handler = CoroutineExceptionHandler { _, failure -> reported += failure }
            val job = launch(Dispatchers.Default + handler) {
                ClickHouseDatasetWarehouse(client).drop("wow_datasets", listOf("ds_orders_v1"))
            }
            asked.await()
            job.cancelAndJoin()
            pending.complete(late)
            verify(exactly = 1) { late.close() }
            reported.assert().isEmpty()

            val ok = mockk<QueryResponse>(relaxed = true)
            CompletableFuture.completedFuture(ok).awaitResponse().assert().isSameAs(ok)
            verify(exactly = 0) { ok.close() }

            val refused = IllegalStateException("refused")
            listOf(CompletionException(refused), refused).forEach { failure ->
                val failed = CompletableFuture<QueryResponse>().apply { completeExceptionally(failure) }
                runCatching { failed.awaitResponse() }.exceptionOrNull().assert()
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessage("refused")
            }

            val rowJson =
                """{"database":"analytics","name":"orders_dist","engine":"Distributed","engine_full":"Distributed('c','analytics','orders')"}"""
            val catalogResponse = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream("$rowJson\n".toByteArray())
            }
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } returns CompletableFuture.completedFuture(catalogResponse)
            val peers = ClickHouseWarehouseCatalog(client, "default", listOf("analytics"))
                .sameRows("analytics", "orders")
            peers.map { it.table }.assert().containsExactly("orders_dist")
            verify(exactly = 1) { catalogResponse.close() }
        }

    private fun columnsResponse(vararg columns: Pair<String, String>): CompletableFuture<QueryResponse> {
        val body = columns.joinToString("\n", postfix = "\n") { (name, type) ->
            """{"name":"$name","type":"$type"}"""
        }
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(body.toByteArray())
        }
        return CompletableFuture.completedFuture(response)
    }

    private fun headerResponse(vararg columns: Pair<String, String>): CompletableFuture<QueryResponse> {
        val names = columns.joinToString(",", prefix = "[", postfix = "]") { (name, _) -> "\"$name\"" }
        val types = columns.joinToString(",", prefix = "[", postfix = "]") { (_, type) -> "\"$type\"" }
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream("$names\n$types\n".toByteArray())
        }
        return CompletableFuture.completedFuture(response)
    }

    /** What the server answers [sql] of a view of [columns]: existence check, no-row header probe, or column rows. */
    private fun viewResponse(sql: String, vararg columns: Pair<String, String>): CompletableFuture<QueryResponse> =
        when {
            sql.startsWith("EXISTS TABLE ") -> {
                val response = mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream("""{"result":0}""".toByteArray())
                }
                CompletableFuture.completedFuture(response)
            }
            sql.endsWith(" LIMIT 0") -> headerResponse(*columns)
            else -> columnsResponse(*columns)
        }

    private fun governedArtifact(): DatasetArtifact = DatasetArtifact(
        context = "shop",
        name = "orders",
        version = 1,
        database = "wow_datasets",
        view = "ds_orders_v1",
        ddl = "CREATE OR REPLACE VIEW `wow_datasets`.`ds_orders_v1` AS SELECT 1",
        scope = DatasetScope(tenantless = true),
        fields = emptyList(),
        sources = listOf("src-1"),
        sourceColumns = emptyList(),
        accessSources = listOf(
            PublishedDatasetAccessSource(
                alias = "o",
                context = "shop",
                aggregate = "order",
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
                attributes = listOf(
                    SourceAccessAttribute("levels", "INTEGER", multiple = true),
                    SourceAccessAttribute("flags", "BOOLEAN", multiple = true),
                ),
            ),
            PublishedDatasetAccessSource(alias = "ref", context = "shop", aggregate = "store"),
        ),
    )

    @OptIn(InternalWowApi::class)
    @Test
    fun `create permits hidden typed access array columns and still rejects unservable exposed columns`() {
        runBlocking {
            val executed = CopyOnWriteArrayList<String>()
            val capturedSettings = CopyOnWriteArrayList<QuerySettings>()
            val client = mockk<Client>()
            every { client.execute(any<String>()) } answers {
                executed += firstArg<String>()
                CompletableFuture.completedFuture(mockk<CommandResponse>(relaxed = true))
            }
            val artifact = governedArtifact()
            val warehouse = ClickHouseDatasetWarehouse(client)
            every { client.query(any<String>(), any<Map<String, Any>>(), capture(capturedSettings)) } answers {
                viewResponse(
                    firstArg<String>(),
                    "id" to "String",
                    "__access_o__raw" to "String",
                    "__access_o_levels" to "Array(Int64)",
                    "__access_o_flags" to "Array(Bool)",
                    "__access_p__records" to "Array(Tuple(access String))",
                )
            }

            warehouse.create(artifact).assert().containsExactly(
                SourceColumn("id", "String"),
                SourceColumn("__access_o__raw", "String"),
                SourceColumn("__access_o_levels", "Array(Int64)"),
                SourceColumn("__access_o_flags", "Array(Bool)"),
                SourceColumn("__access_p__records", "Array(Tuple(access String))"),
            )
            executed.none { it.startsWith("DROP VIEW") }.assert().isTrue()
            // The existence check, the probe of the view, and the read of its columns.
            capturedSettings.assert().hasSize(3)
            capturedSettings.forEach { settings ->
                settings.allSettings.mapKeys { it.key.substringAfterLast("clickhouse_setting_") }
                    .assert()
                    .containsAllEntriesOf(ClickHouseCatalogProtocol.READ_SETTINGS)
                    .containsAllEntriesOf(ClickHouseJsonRows.SETTINGS)
            }

            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                viewResponse(
                    firstArg<String>(),
                    "id" to "String",
                    "__access_o_levels" to "Array(Int64)",
                    "nums" to "Array(Int64)",
                )
            }
            assertThrows<DatasetWarehouseException> {
                runBlocking { warehouse.create(artifact) }
            }.message.assert().contains("nums Array(Int64)")
            executed.any { it == "DROP VIEW IF EXISTS `wow_datasets`.`ds_orders_v1`" }.assert().isTrue()
        }
    }
}
