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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-page cold start, cross-page full reconciliation, cross-page withdrawal, and mid-pagination failure/recovery
 * tests for [DatasetCatalogSubscriber] over [HttpCatalogFeedClient].
 */
class DatasetCatalogPaginationTest {
    @Test
    fun `three-page cold start, cross-page withdrawal, and cross-page full reconciliation stay atomic`(
        @TempDir tempDir: Path,
    ) {
        val lkgBase = tempDir.resolve("paged-lkg.json")
        val phase = AtomicInteger(1)
        val nowMs = AtomicLong(1_000_000L)
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = Instant.ofEpochMilli(nowMs.get())
        }
        val seenRequests = mutableListOf<SeenFeedRequest>()
        withCatalogHandler(
            seenRequests = seenRequests,
            respond = { req -> 200 to pagedPhaseBody(phase.get(), req) },
        ) { port ->
            val options = testOptions(port, lkgBase)
            val lkgFile = DatasetCatalogLkgStore.pathFor(lkgBase, options)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch, clock = clock)

            subscriber.sync().assert().isEqualTo(3)
            datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("orders", "items", "lines")
            seenRequests.all { queryParam(it.query, "limit") == HttpCatalogFeedClient.PAGE_LIMIT.toString() }
                .assert().isTrue()
            val saved1 = DatasetCatalogLkgStore(lkgFile).load()!!
            saved1.schemaVersion.assert().isEqualTo(LkgSnapshot.SCHEMA_VERSION)
            saved1.cursor.assert().isEqualTo(1000L)
            saved1.datasets.map { it.dataset }.assert().containsExactlyInAnyOrder("orders", "items", "lines")

            phase.set(2)
            nowMs.addAndGet(Duration.ofSeconds(30).toMillis())
            subscriber.sync().assert().isEqualTo(2)
            datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("orders", "lines")
            datasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("Orders v2")

            phase.set(3)
            nowMs.addAndGet(Duration.ofMinutes(6).toMillis())
            subscriber.sync().assert().isEqualTo(2)
            datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("orders", "totals")
            DatasetCatalogLkgStore(lkgFile).load()!!.datasets.map { it.dataset }
                .assert().containsExactlyInAnyOrder("orders", "totals")
        }
    }

    @Test
    fun `mid-pagination failure on page 2 leaves datasets and LKG untouched and recovers from page 1`(
        @TempDir tempDir: Path,
    ) {
        val lkgBase = tempDir.resolve("interrupt-lkg.json")
        val mode = AtomicReference("init")
        val page2Entered = CountDownLatch(1)
        val releasePage2 = CountDownLatch(1)
        val server = startInterruptingServer(mode, page2Entered, releasePage2)
        try {
            runBlocking {
                val options = testOptions(server.address.port, lkgBase).copy(
                    reconcileInterval = Duration.ZERO,
                    requestTimeout = Duration.ofMillis(300),
                )
                val lkgFile = DatasetCatalogLkgStore.pathFor(lkgBase, options)
                val datasets = QueryDatasets()
                val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
                subscriber.sync().assert().isEqualTo(1)
                val lkgBefore = Files.readAllBytes(lkgFile)

                mode.set("503")
                assertThrows<IOException> { subscriber.sync() }
                assertUnchanged(datasets, lkgFile, lkgBefore)

                mode.set("malformed")
                assertThrows<IllegalStateException> { subscriber.sync() }
                assertUnchanged(datasets, lkgFile, lkgBefore)

                mode.set("stall")
                assertThrows<HttpTimeoutException> { subscriber.sync() }
                assertUnchanged(datasets, lkgFile, lkgBefore)

                val cancelJob = CoroutineScope(Dispatchers.IO).launch { subscriber.sync() }
                page2Entered.await(5, TimeUnit.SECONDS).assert().isTrue()
                cancelJob.cancel()
                cancelJob.join()
                assertUnchanged(datasets, lkgFile, lkgBefore)

                releasePage2.countDown()
                mode.set("recover")
                subscriber.sync().assert().isEqualTo(3)
                datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("lines", "totals")
                DatasetCatalogLkgStore(lkgFile).load()!!.datasets.map { it.dataset }
                    .assert().containsExactlyInAnyOrder("lines", "totals")
            }
        } finally {
            releasePage2.countDown()
            server.stop(0)
        }
    }

    private fun assertUnchanged(datasets: QueryDatasets, lkgFile: Path, expectedBytes: ByteArray) {
        datasets.all.map { it.name.name }.assert().containsExactly("orders")
        Files.readAllBytes(lkgFile).contentEquals(expectedBytes).assert().isTrue()
    }

    private fun pagedPhaseBody(phase: Int, req: SeenFeedRequest): String {
        val after = queryParam(req.query, "after")
        val incremental = queryParam(req.query, "since") != null
        return when (phase) {
            1 -> when (after) {
                null -> feedJson(1000L, datasetsJson = descriptorJson("orders", 1), next = "p2")
                "p2" -> feedJson(1000L, datasetsJson = descriptorJson("items", 1), next = "p3")
                else -> feedJson(1000L, datasetsJson = descriptorJson("lines", 1), next = null)
            }
            2 -> when (after) {
                null -> feedJson(
                    2000L,
                    incremental = incremental,
                    datasetsJson = descriptorJson("orders", 2),
                    next = "i2",
                )
                else -> feedJson(
                    2000L,
                    incremental = incremental,
                    datasetsJson = descriptorJson("items", 1, status = STATUS_RETIRED),
                    next = null,
                )
            }
            else -> when (after) {
                null -> feedJson(3000L, datasetsJson = descriptorJson("orders", 2), next = "r2")
                else -> feedJson(3000L, datasetsJson = descriptorJson("totals", 1), next = null)
            }
        }
    }

    private fun startInterruptingServer(
        mode: AtomicReference<String>,
        page2Entered: CountDownLatch,
        releasePage2: CountDownLatch,
    ): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/analytics-catalog/publications") { exchange ->
            val after = queryParam(exchange.requestURI.rawQuery.orEmpty(), "after")
            val (status, body) = interruptingResponse(mode.get(), after, page2Entered, releasePage2)
            sendResponse(exchange, status, body)
        }
        start()
    }

    private fun interruptingResponse(
        mode: String,
        after: String?,
        page2Entered: CountDownLatch,
        releasePage2: CountDownLatch,
    ): Pair<Int, String> = when (mode) {
        "init" -> 200 to feedJson(1000L, datasetsJson = descriptorJson("orders", 1))
        "503" -> if (after == null) {
            200 to feedJson(2000L, datasetsJson = descriptorJson("lines", 1), next = "p2")
        } else {
            503 to ""
        }
        "malformed" -> if (after == null) {
            200 to feedJson(2000L, datasetsJson = descriptorJson("lines", 1), next = "p2")
        } else {
            200 to """{"channel":"stable","cursor":2000,"incremental":false,"datasets":[]}"""
        }
        "stall" -> if (after == null) {
            200 to feedJson(2000L, datasetsJson = descriptorJson("lines", 1), next = "p2")
        } else {
            page2Entered.countDown()
            releasePage2.await(5, TimeUnit.SECONDS)
            200 to feedJson(2000L, datasetsJson = descriptorJson("totals", 1), next = null)
        }
        else -> if (after == null) {
            200 to feedJson(3000L, datasetsJson = descriptorJson("lines", 1), next = "p2")
        } else {
            200 to feedJson(3000L, datasetsJson = descriptorJson("totals", 1), next = null)
        }
    }

    private fun sendResponse(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }
}
