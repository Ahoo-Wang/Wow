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

import com.clickhouse.client.api.Client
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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseJsonRows
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ClickHouseDatasetWarehouseCancellationTest {
    @Test
    fun `describe propagates CancellationException and maps warehouse errors to null`(): Unit = runBlocking {
        val client = mockk<Client>()
        val cancelled = CompletableFuture<QueryResponse>().apply { cancel(true) }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns cancelled

        val warehouse = ClickHouseDatasetWarehouse(client)
        assertThrows<CancellationException> {
            runBlocking { warehouse.describe("SELECT 1") }
        }

        val failed = CompletableFuture<QueryResponse>().apply {
            completeExceptionally(IllegalStateException("syntax error"))
        }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns failed
        warehouse.describe("SELECT 1").assert().isNull()
    }

    @Test
    fun `drop propagates CancellationException and wraps warehouse errors in DatasetWarehouseException`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            val cancelled = CompletableFuture<CommandResponse>().apply { cancel(true) }
            every { client.execute(any<String>()) } returns cancelled

            val warehouse = ClickHouseDatasetWarehouse(client)
            assertThrows<CancellationException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }

            val failed = CompletableFuture<CommandResponse>().apply {
                completeExceptionally(IllegalStateException("permission denied"))
            }
            every { client.execute(any<String>()) } returns failed
            assertThrows<DatasetWarehouseException> {
                runBlocking { warehouse.drop("wow_datasets", listOf("ds_orders_v1")) }
            }.message.assert().contains("permission denied")
        }

    @Test
    fun `describe returns null on empty or truncated header and parses two-line header`(): Unit = runBlocking {
        fun responseOf(body: String): CompletableFuture<QueryResponse> {
            val response = mockk<QueryResponse>(relaxed = true)
            every { response.inputStream } returns ByteArrayInputStream(body.toByteArray())
            return CompletableFuture.completedFuture(response)
        }

        val client = mockk<Client>()
        val warehouse = ClickHouseDatasetWarehouse(client)

        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns responseOf("")
        warehouse.describe("SELECT 1").assert().isNull()

        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
            responseOf("""["id"]""" + "\n")
        warehouse.describe("SELECT 1").assert().isNull()

        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
            responseOf("""["id","amount"]""" + "\n" + """["String"]""" + "\n")
        warehouse.describe("SELECT 1").assert().isNull()

        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
            responseOf("""["id","amount"]""" + "\n" + """["String","Decimal(18, 2)"]""" + "\n")
        warehouse.describe("SELECT 1").assert().containsExactly(
            SourceColumn("id", "String"),
            SourceColumn("amount", "Decimal(18, 2)"),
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
                val job = launch(Dispatchers.Default) { catalog.tables("analytics") }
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

            val rowJson = """{"name":"orders","uuid":"u-1","engine":"MergeTree","modified":"2026-01-01","columns":"42"}"""
            val catalogResponse = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream("$rowJson\n".toByteArray())
            }
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } returns CompletableFuture.completedFuture(catalogResponse)
            val tables = ClickHouseWarehouseCatalog(client, "default", listOf("analytics")).tables("analytics")
            tables.map { it.name }.assert().containsExactly("orders")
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
            every { client.query(any<String>(), any<Map<String, Any>>(), capture(capturedSettings)) } returns
                columnsResponse(
                    "id" to "String",
                    "__access_o__raw" to "String",
                    "__access_o_levels" to "Array(Int64)",
                    "__access_o_flags" to "Array(Bool)",
                    "__access_p__records" to "Array(Tuple(access String))",
                )

            warehouse.create(artifact).assert().containsExactly(
                SourceColumn("id", "String"),
                SourceColumn("__access_o__raw", "String"),
                SourceColumn("__access_o_levels", "Array(Int64)"),
                SourceColumn("__access_o_flags", "Array(Bool)"),
                SourceColumn("__access_p__records", "Array(Tuple(access String))"),
            )
            executed.none { it.startsWith("DROP VIEW") }.assert().isTrue()
            capturedSettings.single().allSettings.mapKeys { it.key.substringAfterLast("clickhouse_setting_") }
                .assert()
                .containsAllEntriesOf(ClickHouseCatalogProtocol.READ_SETTINGS)
                .containsAllEntriesOf(ClickHouseJsonRows.SETTINGS)

            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
                columnsResponse(
                    "id" to "String",
                    "__access_o_levels" to "Array(Int64)",
                    "nums" to "Array(Int64)",
                )
            assertThrows<DatasetWarehouseException> {
                runBlocking { warehouse.create(artifact) }
            }.message.assert().contains("nums Array(Int64)")
            executed.any { it == "DROP VIEW IF EXISTS `wow_datasets`.`ds_orders_v1`" }.assert().isTrue()
        }
    }
}
