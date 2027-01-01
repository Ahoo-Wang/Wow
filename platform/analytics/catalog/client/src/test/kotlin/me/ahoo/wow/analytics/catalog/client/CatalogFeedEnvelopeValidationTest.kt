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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies malformed HTTP 200 envelopes omitting `datasets` are refused without wiping live datasets or LKG, as is every
 * answer that is not the feed asked for; and that an answer with a publication without a name, full or incremental,
 * removes no dataset, is not saved, and has every dataset asked for next.
 */
class CatalogFeedEnvelopeValidationTest {
    @Test
    fun `an HTTP 200 JSON envelope omitting datasets is refused and preserves live datasets and LKG`(
        @TempDir tempDir: Path,
    ) {
        assertThrows<IllegalStateException> {
            CatalogFeedReading.read("""{"status":"ok","message":"upstream error"}""".toByteArray())
        }

        val orders = DatasetName.of("shop", "orders")
        val lkgBase = tempDir.resolve("catalog-lkg.json")
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        withCatalogServer(responseBody) { port ->
            val options = testOptions(port, lkgBase).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()
            datasets[orders].assert().isNotNull()
            val lkgFile = DatasetCatalogLkgStore.pathFor(lkgBase, options)
            val lkgBefore = Files.readAllBytes(lkgFile)

            responseBody.set("""{"status":"ok","error":"proxy-maintenance"}""")
            runCatching { subscriber.sync() }.isFailure.assert().isTrue()
            datasets[orders].assert().isNotNull()
            Files.readAllBytes(lkgFile).contentEquals(lkgBefore).assert().isTrue()
        }
    }

    @Test
    fun `an envelope that leaves out a field, or states it in another type, is no feed`() {
        val fields = mapOf(
            "channel" to """"stable"""",
            "cursor" to "7",
            "incremental" to "false",
            "datasets" to "[]",
            "next" to "null",
        )

        fun envelope(stated: Map<String, String>) =
            stated.entries.joinToString(",", "{", "}") { (name, value) -> """"$name":$value""" }.toByteArray()

        CatalogFeedReading.read(envelope(fields)).assert()
            .isEqualTo(CatalogFeedReading.Read(PublicationFeed(channel = "stable", cursor = 7L)))
        val others = mapOf(
            "channel" to listOf("null", "\"\"", "\" \"", "1", "{}"),
            "cursor" to listOf("null", """"7"""", "7.5", "true", "[]"),
            "incremental" to listOf("null", """"false"""", "0", "[]"),
            "datasets" to listOf("null", "{}", """"[]"""", "0", "false"),
            "next" to listOf("\"\"", "\" \"", "1", "true", "{}", "[]"),
        )
        others.forEach { (field, values) ->
            assertThrows<IllegalStateException>(field) { CatalogFeedReading.read(envelope(fields - field)) }
            values.forEach { value ->
                assertThrows<IllegalStateException>("$field: $value") {
                    CatalogFeedReading.read(envelope(fields + (field to value)))
                }
            }
        }
        listOf("null", "[]", "1", """"ok"""").forEach { root ->
            assertThrows<IllegalStateException>(root) { CatalogFeedReading.read(root.toByteArray()) }
        }
    }

    @Test
    fun `an answer that is not the one asked for leaves the datasets, the saved copy and the last good sync as they were`(
        @TempDir tempDir: Path,
    ) {
        val orders = DatasetName.of("shop", "orders")
        val lkgBase = tempDir.resolve("catalog-lkg.json")
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        withCatalogServer(responseBody) { port ->
            val options = testOptions(port, lkgBase).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()
            val lkgFile = DatasetCatalogLkgStore.pathFor(lkgBase, options)
            val saved = Files.readString(lkgFile)
            val lastSuccess = subscriber.lastSuccess

            val next = feedJson(2000L, datasetsJson = descriptorJson("lines", 1))
            listOf(
                next.replaceFirst(""""channel":"stable"""", """"channel":"canary""""),
                feedJson(2000L, incremental = true, datasetsJson = descriptorJson("lines", 1)),
                """{"channel":"stable","cursor":2000,"incremental":false,"next":null}""",
                """{"channel":"stable","cursor":2000,"incremental":false,"datasets":null,"next":null}""",
                """{"channel":"stable","cursor":2000,"incremental":false,"datasets":{},"next":null}""",
                """{"cursor":2000,"incremental":false,"datasets":[],"next":null}""",
                """{"channel":"stable","incremental":false,"datasets":[],"next":null}""",
                """{"channel":"stable","cursor":2000,"datasets":[],"next":null}""",
                """{"channel":"stable","cursor":2000,"incremental":false,"datasets":[]}""",
                """{"channel":"stable","cursor":2000,"incremental":false,"datasets":[],"next":""}""",
                """{"channel":"stable","cursor":2000,"incremental":false,"datasets":[],"next":1}""",
                """{"channel":"stable","cursor":2000,"incremental":false,""" +
                    """"datasets":[${descriptorJson("lines", 1)}],"next":"p2","next":null}""",
            ).forEach { answer ->
                responseBody.set(answer)
                // The node goes on with what it has, and says that the catalog gave it no feed.
                subscriber.initialSync()
                subscriber.degraded.assert().describedAs(answer)
                    .isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
                datasets.all.map { it.name }.assert().describedAs(answer).containsExactly(orders)
                Files.readString(lkgFile).assert().describedAs(answer).isEqualTo(saved)
                subscriber.lastSuccess.assert().describedAs(answer).isEqualTo(lastSuccess)
            }

            responseBody.set(next)
            subscriber.sync()
            subscriber.degraded.assert().isNull()
            datasets.all.map { it.name }.assert().containsExactly(DatasetName.of("shop", "lines"))
        }
    }

    @Test
    fun `a full feed with a publication that names no dataset removes none, says so, and is asked for again`(
        @TempDir tempDir: Path,
    ) {
        val orders = DatasetName.of("shop", "orders")
        val lines = DatasetName.of("shop", "lines")
        val totals = DatasetName.of("shop", "totals")
        val nameless = """{"name":"shop.orders","context":"shop","catalogVersion":2}"""
        val responseBody = AtomicReference(
            feedJson(1000L, datasetsJson = listOf(nameless, descriptorJson("orders", 1)).joinToString(",")),
        )
        val requests = mutableListOf<SeenFeedRequest>()
        withCatalogServer(responseBody, requests) { port ->
            // The first full feed that names each of its datasets is what incremental polls go on from.
            val options = testOptions(port, tempDir.resolve("catalog-lkg.json"))
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()
            subscriber.synced.assert().isTrue()
            datasets[orders].assert().isNotNull()

            val retired = descriptorJson("totals", 1, status = "RETIRED")
            responseBody.set(
                feedJson(1001L, datasetsJson = listOf(nameless, descriptorJson("lines", 1), retired).joinToString(",")),
            )
            subscriber.sync()
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_FEED_INCOMPLETE)
            val health = datasetCatalogHealth(subscriber)
            health.status.assert().isEqualTo(Status("DEGRADED"))
            health.details["degraded"].assert().isEqualTo("catalog-feed-incomplete")
            // What reads is served, and what the feed no longer names stays: it may be the one without a name.
            datasets[orders].assert().isNotNull()
            datasets[lines].assert().isNotNull()
            datasets[totals].assert().isNull()

            // Nothing of it is saved: a copy is what a feed that names each of its datasets left.
            val store = DatasetCatalogLkgStore(
                DatasetCatalogLkgStore.pathFor(tempDir.resolve("catalog-lkg.json"), options),
            )
            store.load().assert().isNull()

            responseBody.set(feedJson(1002L, datasetsJson = descriptorJson("lines", 1)))
            subscriber.sync()
            subscriber.degraded.assert().isNull()
            datasets[orders].assert().isNull()
            datasets[lines].assert().isNotNull()
            store.load()!!.datasets.map { it.name }.assert().containsExactly("shop.lines")
            requests.map { "since=" in it.query }.assert().containsExactly(false, false, false)
        }
    }

    @Test
    fun `an incremental feed with a publication that names no dataset is not saved, and a full one is asked for next`(
        @TempDir tempDir: Path,
    ) {
        val nameless = """{"name":"shop.orders","context":"shop","catalogVersion":2}"""
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("lines", 1)))
        val requests = mutableListOf<SeenFeedRequest>()
        withCatalogServer(responseBody, requests) { port ->
            val lkgBase = tempDir.resolve("catalog-lkg.json")
            val options = testOptions(port, lkgBase)
            val store = DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkgBase, options))
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            fun served() = datasets.all.map { it.name.name }
            subscriber.sync()
            val saved = Files.readString(store.path)

            // What it names is served. Its cursor is past the change it does not name, which no `since` gives again.
            val changed = "$nameless,${descriptorJson("totals", 1)}"
            responseBody.set(feedJson(1001L, incremental = true, datasetsJson = changed))
            subscriber.sync().assert().isEqualTo(1)
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_FEED_INCOMPLETE)
            served().assert().containsExactlyInAnyOrder("lines", "totals")
            Files.readString(store.path).assert().isEqualTo(saved)

            // A poll that fails in between does not make the next one incremental again.
            responseBody.set("""{"status":"ok","error":"proxy-maintenance"}""")
            runCatching { subscriber.sync() }.isFailure.assert().isTrue()
            val all = listOf("orders", "totals").joinToString(",") { descriptorJson(it, 1) }
            responseBody.set(feedJson(1002L, datasetsJson = all))
            subscriber.sync()
            subscriber.degraded.assert().isNull()
            served().assert().containsExactlyInAnyOrder("orders", "totals")
            store.load()!!.datasets.map { it.name }.assert().containsExactlyInAnyOrder("shop.orders", "shop.totals")

            // Nothing is left to ask for: the polls go on from the cursor.
            responseBody.set(feedJson(1003L, incremental = true, datasetsJson = ""))
            subscriber.sync().assert().isEqualTo(0)
            requests.map { "since=" in it.query }.assert().containsExactly(false, true, false, false, true)
        }
    }

    @Test
    fun `a node that starts on a full feed with a publication that names no dataset keeps the copy saved before`(
        @TempDir tempDir: Path,
    ) {
        val orders = DatasetName.of("shop", "orders")
        val lines = DatasetName.of("shop", "lines")
        val nameless = """{"name":"shop.orders","context":"shop","catalogVersion":2}"""
        val both = listOf(descriptorJson("orders", 1), descriptorJson("lines", 1)).joinToString(",")
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = both))
        withCatalogServer(responseBody) { port ->
            val lkgBase = tempDir.resolve("catalog-lkg.json")
            val options = testOptions(port, lkgBase)
            val store = DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkgBase, options))
            fun saved() = store.load()!!.datasets.map { it.name }
            DatasetCatalogSubscriber(QueryDatasets(), options, launch = testCatalogLaunch).sync()
            saved().assert().containsExactlyInAnyOrder("shop.orders", "shop.lines")
            val before = Files.readString(store.path)

            // Started again, the node has not applied what the feed leaves out: only the copy still has it.
            responseBody.set(feedJson(1001L, datasetsJson = "$nameless,${descriptorJson("lines", 1)}"))
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()
            datasets.all.map { it.name }.assert().containsExactly(lines)
            val health = datasetCatalogHealth(subscriber)
            health.status.assert().isEqualTo(Status("DEGRADED"))
            health.details["degraded"].assert().isEqualTo("catalog-feed-incomplete")
            Files.readString(store.path).assert().isEqualTo(before)

            // So a node that starts while the catalog is down serves both.
            val cold = QueryDatasets()
            DatasetCatalogSubscriber(
                cold,
                options,
                launch = testCatalogLaunch,
                client = CatalogFeedClient { throw IOException("catalog down") },
            ).initialSync()
            cold.all.map { it.name }.assert().containsExactlyInAnyOrder(orders, lines)

            // The first full feed that names each of its datasets says which are gone, and is saved.
            responseBody.set(feedJson(1002L, datasetsJson = descriptorJson("lines", 2)))
            subscriber.sync()
            subscriber.degraded.assert().isNull()
            datasets.all.map { it.name }.assert().containsExactly(lines)
            saved().assert().containsExactly("shop.lines")
            store.load()!!.cursor.assert().isEqualTo(1002L)
        }
    }

    @Test
    fun `an unnamed publication on a middle page removes nothing, preserves LKG, and keeps next poll full`(
        @TempDir tempDir: Path,
    ) {
        val orders = DatasetName.of("shop", "orders")
        val lines = DatasetName.of("shop", "lines")
        val totals = DatasetName.of("shop", "totals")
        val nameless = """{"name":"shop.orders","context":"shop","catalogVersion":2}"""
        val lkgBase = tempDir.resolve("catalog-lkg.json")
        var phase = 1
        val requests = mutableListOf<SeenFeedRequest>()
        withCatalogHandler(
            seenRequests = requests,
            respond = { req ->
                val after = queryParam(req.query, "after")
                val body = when (phase) {
                    1 -> feedJson(1000L, datasetsJson = "${descriptorJson("orders", 1)},${descriptorJson("lines", 1)}")
                    2 -> when (after) {
                        null -> feedJson(1001L, datasetsJson = descriptorJson("lines", 2), next = "p2")
                        "p2" -> feedJson(1001L, datasetsJson = nameless, next = "p3")
                        else -> feedJson(1001L, datasetsJson = descriptorJson("totals", 1), next = null)
                    }
                    else -> feedJson(1002L, datasetsJson = descriptorJson("lines", 2))
                }
                200 to body
            },
        ) { port ->
            var nowMs = 1_000_000L
            val clock = object : java.time.Clock() {
                override fun getZone() = java.time.ZoneOffset.UTC
                override fun withZone(zone: java.time.ZoneId) = this
                override fun instant() = java.time.Instant.ofEpochMilli(nowMs)
            }
            val options = testOptions(port, lkgBase).copy(reconcileInterval = Duration.ofMinutes(5))
            val store = DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkgBase, options))
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch, clock = clock)
            subscriber.sync()
            val savedBefore = Files.readString(store.path)

            // Reconcile on phase 2 with unnamed entry on page 2 of 3.
            nowMs += Duration.ofMinutes(6).toMillis()
            phase = 2
            subscriber.sync()
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_FEED_INCOMPLETE)
            datasets[orders].assert().isNotNull()
            datasets[lines]!!.title.assert().isEqualTo("Orders v2")
            datasets[totals].assert().isNotNull()
            Files.readString(store.path).assert().isEqualTo(savedBefore)

            // Even before reconcileInterval elapses, the next poll is full because phase 2 had an unnamed entry.
            nowMs += Duration.ofSeconds(10).toMillis()
            phase = 3
            val requestsBefore = requests.size
            subscriber.sync()
            requests.drop(requestsBefore).single().query.assert().doesNotContain("since=")
            subscriber.degraded.assert().isNull()
            datasets[orders].assert().isNull()
            datasets[totals].assert().isNull()
            datasets[lines].assert().isNotNull()
        }
    }

    @Test
    fun `an empty list of datasets is a feed, and takes every dataset away`(@TempDir tempDir: Path) {
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        withCatalogServer(responseBody) { port ->
            val lkgBase = tempDir.resolve("catalog-lkg.json")
            val options = testOptions(port, lkgBase).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()
            datasets.all.assert().hasSize(1)

            responseBody.set(feedJson(1001L, datasetsJson = ""))
            subscriber.sync().assert().isEqualTo(1)
            datasets.all.assert().isEmpty()
            subscriber.degraded.assert().isNull()
            val saved = DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkgBase, options)).load()
            saved!!.datasets.assert().isEmpty()
        }
    }
}
