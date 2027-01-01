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

@file:OptIn(ExperimentalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Per-selection isolation, `savedAt` reporting, channel verification, and credential-free digesting of
 * [DatasetCatalogLkgStore] / [DatasetCatalogSubscriber] (#10447).
 */
class DatasetCatalogLkgTest {
    private val savedAt = 1_700_000_000_123L
    private val fixedClock = Clock.fixed(Instant.ofEpochMilli(savedAt), ZoneOffset.UTC)
    private val failingClient = CatalogFeedClient { throw IOException("catalog down") }

    private fun canaryFeed(): PublicationFeed = PublicationFeed(
        channel = "canary",
        cursor = 42L,
        datasets = listOf(
            Publication(
                name = "shop.orders",
                context = "shop",
                dataset = "orders",
                schema = PublicationSchema(
                    mapOf("tenant_id" to PublicationField(kind = "scalar", types = listOf("string"))),
                ),
                scope = PublicationScope(tenant = "tenant_id"),
                channel = "canary",
                status = "PUBLISHED",
            ),
        ),
    )

    private fun canaryOptions(baseLkg: Path) = DatasetCatalogOptions(
        endpoint = "http://catalog.internal:8087",
        app = "eshop-web",
        contexts = listOf("ordering"),
        tags = listOf("retail"),
        channel = "canary",
        lkgPath = baseLkg,
    )

    @Test
    fun `LKG snapshot should be isolated per selection and expose savedAt when served`(@TempDir tempDir: Path): Unit =
        runBlocking {
            val options = canaryOptions(tempDir.resolve("catalog-lkg.json"))
            val writer = DatasetCatalogSubscriber(
                QueryDatasets(),
                options,
                launch = testCatalogLaunch,
                client = CatalogFeedClient { CatalogFeedReading.Read(canaryFeed()) },
                clock = fixedClock,
            )
            writer.sync().assert().isEqualTo(1)

            val savedFile = Files.list(tempDir).use { it.toList() }.single()
            savedFile.fileName.toString().assert().matches("""catalog-lkg\.json\.[0-9a-f]{16}""")

            val mismatched = listOf(
                "channel" to options.copy(channel = "stable"),
                "app" to options.copy(app = "other-app"),
                "contexts" to options.copy(contexts = listOf("billing")),
                "tags" to options.copy(tags = listOf("finance")),
                "endpoint" to options.copy(endpoint = "http://other-catalog.internal:8087"),
            )
            mismatched.forEach { (label, other) ->
                val coldDatasets = QueryDatasets()
                val cold = DatasetCatalogSubscriber(
                    coldDatasets,
                    other,
                    launch = testCatalogLaunch,
                    client = failingClient,
                )
                cold.initialSync()
                coldDatasets[DatasetName.of("shop", "orders")].assert().describedAs(label).isNull()
                val health = datasetCatalogHealth(cold)
                health.status.assert().describedAs(label).isEqualTo(Status.DOWN)
                health.details["servingLkg"].assert().describedAs(label).isEqualTo(false)
                health.details.containsKey("savedAt").assert().describedAs(label).isFalse()
            }

            val sameDatasets = QueryDatasets()
            val same = DatasetCatalogSubscriber(
                sameDatasets,
                options,
                launch = testCatalogLaunch,
                client = failingClient,
            )
            same.initialSync()
            sameDatasets[DatasetName.of("shop", "orders")].assert().isNotNull()
            val sameHealth = datasetCatalogHealth(same)
            sameHealth.status.assert().isEqualTo(Status("DEGRADED"))
            sameHealth.details["servingLkg"].assert().isEqualTo(true)
            sameHealth.details["savedAt"].assert().isEqualTo(savedAt)

            // No LKG path configured -> cold start reports DOWN without savedAt.
            val withoutLkg = DatasetCatalogSubscriber(
                QueryDatasets(),
                options.copy(lkgPath = null),
                launch = testCatalogLaunch,
                client = failingClient,
            )
            withoutLkg.initialSync()
            datasetCatalogHealth(withoutLkg).status.assert().isEqualTo(Status.DOWN)
        }

    @Test
    fun `a withdrawal a listener has not accepted should not be served again by a restart`(
        @TempDir tempDir: Path
    ): Unit =
        runBlocking {
            val options = canaryOptions(tempDir.resolve("catalog-lkg.json"))
            val store = DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options))
            val orders = DatasetName.of("shop", "orders")
            val published = canaryFeed()
            val retired = published.copy(datasets = published.datasets.map { it.copy(status = STATUS_RETIRED) })
            val feeds = ArrayDeque(listOf(published, retired, published))
            val datasets = QueryDatasets()
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) =
                        check(change !is QueryDatasetChange.Removed) { "refused" }

                    override fun apply(change: QueryDatasetChange) = Unit
                },
            )
            val subscriber = DatasetCatalogSubscriber(
                datasets,
                options,
                launch = testCatalogLaunch,
                client = CatalogFeedClient { CatalogFeedReading.Read(feeds.removeFirst()) },
                clock = fixedClock,
            )
            subscriber.sync()
            store.load()!!.datasets.assert().hasSize(1)

            subscriber.sync().assert().isEqualTo(0)
            datasets[orders].assert().isNotNull()
            store.load()!!.datasets.assert().isEmpty()

            // Published again, unchanged: it is one to serve after a restart.
            subscriber.sync().assert().isEqualTo(0)
            store.load()!!.datasets.assert().hasSize(1)
        }

    @Test
    fun `LKG file name and content should ignore headers and endpoint user info, and reject a mismatched channel`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val options = canaryOptions(tempDir.resolve("catalog-lkg.json"))
        val feed = canaryFeed()
        DatasetCatalogSubscriber(
            QueryDatasets(),
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(feed) },
            clock = fixedClock,
        ).sync().assert().isEqualTo(1)

        val savedFile = Files.list(tempDir).use { it.toList() }.single()
        val savedContent = Files.readString(savedFile)
        val withSecrets = options.copy(
            endpoint = "http://alice:s3cr3t@catalog.internal:8087",
            headers = mapOf("Authorization" to "Bearer secret-token", "X-Custom" to "value"),
            contexts = listOf(" ", "ordering"),
            tags = listOf(" ", "retail"),
        )
        DatasetCatalogSubscriber(
            QueryDatasets(),
            withSecrets,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(feed) },
            clock = fixedClock,
        ).sync().assert().isEqualTo(1)
        Files.list(tempDir).use { it.toList() }.assert().containsExactly(savedFile)
        Files.readString(savedFile).assert().isEqualTo(savedContent)
        DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options.copy(app = " ")).assert()
            .isEqualTo(DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options.copy(app = null)))
        assertThrows<IllegalArgumentException> { DatasetCatalogLkgStore.pathFor(Path.of("/"), options) }
        Files.writeString(savedFile, savedContent.replace("\"channel\":\"canary\"", "\"channel\":\"stable\""))
        val logger = LoggerFactory.getLogger(DatasetCatalogSubscriber::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val renamedDatasets = QueryDatasets()
            val renamed = DatasetCatalogSubscriber(renamedDatasets, options, testCatalogLaunch, failingClient)
            renamed.initialSync()
            renamedDatasets[DatasetName.of("shop", "orders")].assert().isNull()
            datasetCatalogHealth(renamed).let { health ->
                health.status.assert().isEqualTo(Status.DOWN)
                health.details["servingLkg"].assert().isEqualTo(false)
            }
            appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .any { "stable" in it && "canary" in it }.assert().isTrue()
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `corrupt LKG snapshot log records exception class and parse location without echoing payload text`(
        @TempDir tempDir: Path,
    ) {
        val marker = "SECRET-LKG-VALUE-5541"
        val file = tempDir.resolve("corrupt-lkg.json")
        Files.writeString(file, """{"channel":"stable","broken": $marker}""")
        val logger = LoggerFactory.getLogger(DatasetCatalogLkgStore::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            DatasetCatalogLkgStore(file).load().assert().isNull()
            val warns = appender.list.filter { it.level == Level.WARN }
            warns.assert().hasSize(1)
            val event = warns.single()
            event.formattedMessage.assert().doesNotContain(marker).contains("line 1, column ")
            event.throwableProxy.assert().isNull()

            appender.list.clear()
            val overflowingToken = "1e2147483648"
            Files.writeString(file, """{"schemaVersion":1,"n":$overflowingToken}""")
            DatasetCatalogLkgStore(file).load().assert().isNull()
            val overflowWarns = appender.list.filter { it.level == Level.WARN }
            overflowWarns.assert().hasSize(1)
            val overflowEvent = overflowWarns.single()
            overflowEvent.formattedMessage.assert()
                .doesNotContain(overflowingToken)
                .contains("tools.jackson.")
                .contains("line 1, column ")
            overflowEvent.throwableProxy.assert().isNull()
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `cold start skips LKG snapshot entries with invalid dataset names and serves valid ones`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val options = canaryOptions(tempDir.resolve("catalog-lkg.json"))
        val lkgFile = DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options)
        val valid = canaryFeed().datasets.single()
        val invalid = valid.copy(name = "shop.1bad", context = "shop", dataset = "1bad")
        DatasetCatalogLkgStore(lkgFile).save(
            LkgSnapshot(
                channel = options.channel,
                cursor = 42L,
                savedAt = savedAt,
                datasets = listOf(invalid, valid),
            ),
        )
        val logger = LoggerFactory.getLogger(DatasetCatalogSubscriber::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val coldDatasets = QueryDatasets()
            val cold = DatasetCatalogSubscriber(
                coldDatasets,
                options,
                launch = testCatalogLaunch,
                client = failingClient,
            )
            cold.initialSync()
            cold.servingLkg.assert().isTrue()
            cold.appliedCount.assert().isEqualTo(1)
            coldDatasets[DatasetName.of("shop", "orders")].assert().isNotNull()
            appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .any { "no valid dataset" in it && "1bad" !in it }
                .assert().isTrue()
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `LKG store writes schemaVersion 1 and fails closed on missing or unsupported schemaVersion`(
        @TempDir tempDir: Path,
    ) {
        val file = tempDir.resolve("versioned-lkg.json")
        val store = DatasetCatalogLkgStore(file)
        store.save(
            LkgSnapshot(
                channel = "stable",
                cursor = 7L,
                savedAt = savedAt,
                datasets = canaryFeed().datasets,
            ),
        )
        val raw = Files.readString(file)
        raw.assert().contains(""""schemaVersion":1""")
        store.load().assert().isNotNull()

        val secret = "SECRET-VERSION-TOKEN-9911"
        val invalidPayloads = listOf(
            "missing" to """{"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[],"note":"$secret"}""",
            "null" to """{"schemaVersion":null,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "zero" to """{"schemaVersion":0,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "negative" to """{"schemaVersion":-1,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "future" to """{"schemaVersion":2,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "string" to """{"schemaVersion":"1","channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "float" to """{"schemaVersion":1.5,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "boolean" to """{"schemaVersion":true,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":[]}""",
            "array_root" to """[{"schemaVersion":1,"secret":"$secret"}]""",
            // A copy without a list of datasets is a broken one, not that of an empty catalog.
            "no_datasets" to """{"schemaVersion":1,"channel":"stable","cursor":7,"savedAt":$savedAt,"note":"$secret"}""",
            "null_datasets" to """{"schemaVersion":1,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":null}""",
            "object_datasets" to
                """{"schemaVersion":1,"channel":"stable","cursor":7,"savedAt":$savedAt,"datasets":{"a":"$secret"}}""",
        )
        val logger = LoggerFactory.getLogger(DatasetCatalogLkgStore::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            invalidPayloads.forEach { (label, json) ->
                appender.list.clear()
                Files.writeString(file, json)
                store.load().assert().describedAs(label).isNull()
                val warns = appender.list.filter { it.level == Level.WARN }
                warns.assert().describedAs(label).hasSize(1)
                warns.single().formattedMessage.assert().describedAs(label).doesNotContain(secret)
            }
        } finally {
            logger.detachAppender(appender)
        }
    }
}
