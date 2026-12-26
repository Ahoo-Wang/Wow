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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spring.boot.observability.HealthAutoConfiguration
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
 * [DatasetCatalogLkgStore] / [HostDatasetCatalogSubscriber] (#10447).
 */
class HostDatasetCatalogLkgTest {
    private val savedAt = 1_700_000_000_123L
    private val fixedClock = Clock.fixed(Instant.ofEpochMilli(savedAt), ZoneOffset.UTC)
    private val failingClient = CatalogFeedClient { throw IOException("catalog down") }

    private fun canaryFeed(): CatalogDatasetPublications.Feed = CatalogDatasetPublications.Feed(
        channel = "canary",
        cursor = 42L,
        datasets = listOf(
            CatalogDatasetPublications.Descriptor(
                name = "shop.orders",
                context = "shop",
                dataset = "orders",
                schema = CatalogDatasetPublications.Schema(
                    mapOf("tenant_id" to CatalogDatasetPublications.Field(kind = "scalar", types = listOf("string"))),
                ),
                scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
                channel = "canary",
                status = "PUBLISHED",
            ),
        ),
    )

    private fun canaryOptions(baseLkg: Path) = HostDatasetCatalogOptions(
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
            val writer = HostDatasetCatalogSubscriber(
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
                val cold = HostDatasetCatalogSubscriber(
                    coldDatasets,
                    other,
                    launch = testCatalogLaunch,
                    client = failingClient,
                )
                cold.initialSync()
                coldDatasets[AggregateType("shop", "orders")].assert().describedAs(label).isNull()
                val health = HealthAutoConfiguration.datasetCatalogHealth(cold)
                health.status.assert().describedAs(label).isEqualTo(Status.DOWN)
                health.details["servingLkg"].assert().describedAs(label).isEqualTo(false)
                health.details.containsKey("savedAt").assert().describedAs(label).isFalse()
            }

            val sameDatasets = QueryDatasets()
            val same = HostDatasetCatalogSubscriber(
                sameDatasets,
                options,
                launch = testCatalogLaunch,
                client = failingClient,
            )
            same.initialSync()
            sameDatasets[AggregateType("shop", "orders")].assert().isNotNull()
            val sameHealth = HealthAutoConfiguration.datasetCatalogHealth(same)
            sameHealth.status.assert().isEqualTo(HealthAutoConfiguration.DEGRADED)
            sameHealth.details["servingLkg"].assert().isEqualTo(true)
            sameHealth.details["savedAt"].assert().isEqualTo(savedAt)

            // No LKG path configured -> cold start reports DOWN without savedAt.
            val withoutLkg = HostDatasetCatalogSubscriber(
                QueryDatasets(),
                options.copy(lkgPath = null),
                launch = testCatalogLaunch,
                client = failingClient,
            )
            withoutLkg.initialSync()
            HealthAutoConfiguration.datasetCatalogHealth(withoutLkg).status.assert().isEqualTo(Status.DOWN)
        }

    @Test
    fun `LKG file name and content should ignore headers and endpoint user info, and reject a mismatched channel`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val options = canaryOptions(tempDir.resolve("catalog-lkg.json"))
        val feed = canaryFeed()
        HostDatasetCatalogSubscriber(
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
        HostDatasetCatalogSubscriber(
            QueryDatasets(),
            withSecrets,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(feed) },
            clock = fixedClock,
        ).sync().assert().isEqualTo(1)
        Files.list(tempDir).use { it.toList() }.assert().containsExactly(savedFile)
        Files.readString(savedFile).assert().isEqualTo(savedContent)

        // Blank app normalizes to the same path as absent app; a root path without a file name is refused.
        DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options.copy(app = " ")).assert()
            .isEqualTo(DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options.copy(app = null)))
        assertThrows<IllegalArgumentException> { DatasetCatalogLkgStore.pathFor(Path.of("/"), options) }

        // A file under the right name that holds another channel is ignored, and the WARN names both channels.
        Files.writeString(savedFile, savedContent.replace("\"channel\":\"canary\"", "\"channel\":\"stable\""))
        val logger = LoggerFactory.getLogger(HostDatasetCatalogSubscriber::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val renamedDatasets = QueryDatasets()
            val renamed = HostDatasetCatalogSubscriber(
                renamedDatasets,
                options,
                launch = testCatalogLaunch,
                client = failingClient,
            )
            renamed.initialSync()
            renamedDatasets[AggregateType("shop", "orders")].assert().isNull()
            val health = HealthAutoConfiguration.datasetCatalogHealth(renamed)
            health.status.assert().isEqualTo(Status.DOWN)
            health.details["servingLkg"].assert().isEqualTo(false)
            appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .any { "stable" in it && "canary" in it }
                .assert().isTrue()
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
        } finally {
            logger.detachAppender(appender)
        }
    }
}
