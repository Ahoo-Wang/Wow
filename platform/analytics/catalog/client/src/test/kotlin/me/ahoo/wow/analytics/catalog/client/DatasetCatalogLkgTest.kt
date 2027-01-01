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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.net.ConnectException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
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
            savedFile.fileName.toString().assert().isEqualTo("catalog-lkg.json.b25000bb541a5ac3")
            DatasetCatalogLkgStore(savedFile).load()!!.schemaVersion.assert().isEqualTo(LkgSnapshot.SCHEMA_VERSION)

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
            datasets[orders].assert().isNull()
            store.load()!!.datasets.assert().isEmpty()

            // Published again, unchanged: it is served again, and is one to serve after a restart.
            subscriber.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNotNull()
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

    /** A catalog that answers its full feed with [all], or refuses it while that is null, and what changed with [changed]. */
    private class GivenCatalog : CatalogFeedClient {
        var all: List<Publication>? = null

        /** How many publications of the full feed name no dataset. */
        var unnamed = 0

        /** The publications of any answer this node cannot read. */
        var unread: List<UnreadPublication> = emptyList()
        var changed: List<Publication> = emptyList()

        /** Whether the catalog is not reached at all. */
        var down = false

        override suspend fun fetch(since: Long?): CatalogFeedReading.Read {
            if (down) throw ConnectException("refused")
            val listed = if (since == null) all ?: throw IOException("returned HTTP 503") else changed
            return CatalogFeedReading.Read(
                feed = PublicationFeed(
                    cursor = (since ?: 0L) + 1_000L,
                    incremental = since != null,
                    datasets = listed,
                ),
                unread = unread,
                unnamed = if (since == null) unnamed else 0,
            )
        }
    }

    /**
     * A node whose every poll asks for the full feed first, over the copy of `orders` and `items` saved in a folder.
     * The catalog's datasets replace those of its [files].
     */
    private inner class CopiedNode(tempDir: Path, files: List<QueryDataset> = emptyList()) {
        private val options = DatasetCatalogOptions(
            endpoint = "http://catalog",
            reconcileInterval = Duration.ZERO,
            lkgPath = tempDir.resolve("lkg.json"),
            precedence = DatasetPrecedence.CATALOG_FIRST,
        )
        private val store = DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(options.lkgPath!!, options))

        /** What the listener throws of a change before it is made, and once it is. */
        var refuses: (QueryDatasetChange) -> Exception? = { null }
        var fails: (QueryDatasetChange) -> Exception? = { null }
        val datasets = QueryDatasets(files).apply {
            listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        refuses(change)?.let { throw it }
                    }

                    override fun apply(change: QueryDatasetChange) {
                        fails(change)?.let { throw it }
                    }
                },
            )
        }
        val catalog = GivenCatalog()
        val subscriber = DatasetCatalogSubscriber(datasets, options, testCatalogLaunch, catalog, fixedClock)

        init {
            save(shopPublication("orders"), shopPublication("items"))
        }

        fun save(vararg publications: Publication) {
            store.save(LkgSnapshot(cursor = 42L, savedAt = savedAt, datasets = publications.toList()))
        }

        /** The datasets of the copy, each with its version. */
        fun saved(): Map<String, Int> = store.load()!!.datasets.associate { it.dataset to it.catalogVersion }

        fun served(): List<String> = datasets.all.map { it.name.name }

        /** This node's subscription, started again over [restarted], its files' datasets, while the catalog is down. */
        suspend fun restartedOver(restarted: QueryDatasets): DatasetCatalogSubscriber =
            DatasetCatalogSubscriber(restarted, options, testCatalogLaunch, failingClient, fixedClock).also {
                it.initialSync()
                it.servingLkg.assert().isTrue()
            }
    }

    private val orders = DatasetName.of("shop", "orders")

    private fun fileOrders(): QueryDataset = QueryDataset.of(orders) {
        tenant("tenant_id")
        title("From File")
        field("tenant_id") {}
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a copy a node does not serve all of should stay as it is until a full feed completes the set`(
        committing: Boolean,
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        val hinders = { change: QueryDatasetChange ->
            IllegalStateException("not here").takeIf { change.dataset.name.name == "orders" }
        }
        if (committing) node.fails = hinders else node.refuses = hinders
        node.subscriber.initialSync()
        node.subscriber.servingLkg.assert().isTrue()

        node.catalog.changed = listOf(shopPublication("lines"))
        node.subscriber.sync().assert().isEqualTo(1)
        node.subscriber.appliedCount.assert().isEqualTo(2)
        node.saved().keys.assert().containsExactlyInAnyOrder("orders", "items")

        node.fails = { null }
        node.refuses = { null }
        node.catalog.all = listOf(shopPublication("orders"), shopPublication("items"), shopPublication("lines"))
        node.subscriber.sync()
        node.served().assert().containsExactlyInAnyOrder("orders", "items", "lines")
        node.saved().keys.assert().containsExactlyInAnyOrder("orders", "items", "lines")
    }

    @Test
    fun `a copy with a publication that names no dataset should stay as it is until a full feed completes the set`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        node.save(shopPublication("items"), shopPublication("1bad"))
        node.subscriber.initialSync()
        node.catalog.changed = listOf(shopPublication("lines"))
        node.subscriber.sync().assert().isEqualTo(1)
        node.saved().keys.assert().containsExactlyInAnyOrder("items", "1bad")
    }

    @Test
    fun `a full feed whose pass ends early should complete no set`(@TempDir tempDir: Path): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        // A node that just started does not serve what the answer does not name.
        node.catalog.all = listOf(shopPublication("orders"))
        node.catalog.unnamed = 1
        node.subscriber.sync().assert().isEqualTo(1)
        node.saved().keys.assert().containsExactlyInAnyOrder("orders", "items")

        node.catalog.all = listOf(shopPublication("orders"), shopPublication("items"))
        node.catalog.unnamed = 0
        node.refuses = { CancellationException("cancelled") }
        assertThrows<CancellationException> { node.subscriber.sync() }
        node.refuses = { null }
        node.catalog.all = null
        node.catalog.changed = listOf(shopPublication("lines"))
        node.subscriber.sync().assert().isEqualTo(1)
        node.served().assert().containsExactlyInAnyOrder("orders", "lines")
        node.saved().keys.assert().containsExactlyInAnyOrder("orders", "items")
    }

    @Test
    fun `a dataset whose new version a listener refuses should stay in the copy as it is served`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        node.subscriber.initialSync()
        node.subscriber.appliedCount.assert().isEqualTo(2)
        node.catalog.all = listOf(shopPublication("orders"))
        node.catalog.unnamed = 1
        node.subscriber.sync()
        node.saved().assert().isEqualTo(mapOf("orders" to 1, "items" to 1))

        node.refuses = { change ->
            UnsupportedOperationException("not here").takeIf { change.dataset.name.name == "items" }
        }
        node.catalog.all = listOf(shopPublication("items", version = 2), shopPublication("orders", version = 2))
        node.catalog.unnamed = 0
        node.subscriber.sync().assert().isEqualTo(1)
        node.saved().assert().isEqualTo(mapOf("orders" to 2, "items" to 1))

        node.catalog.all = null
        node.catalog.changed = listOf(shopPublication("lines"))
        node.subscriber.sync().assert().isEqualTo(1)
        node.saved().assert().isEqualTo(mapOf("orders" to 2, "items" to 1, "lines" to 1))
        node.served().assert().containsExactlyInAnyOrder("orders", "items", "lines")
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

    @Test
    fun `catalog-first unreadable publication stays withheld across LKG cold-start restart until retired`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val options = canaryOptions(tempDir.resolve("catalog-first-unread-lkg.json"))
            .copy(precedence = DatasetPrecedence.CATALOG_FIRST)
        val reads = ArrayDeque(
            listOf(
                CatalogFeedReading.Read(canaryFeed()),
                CatalogFeedReading.Read(
                    PublicationFeed(channel = options.channel, cursor = 43L, incremental = true),
                    unread = listOf(UnreadPublication(orders, "unsupported schema")),
                ),
            ),
        )
        val onlineDatasets = QueryDatasets(listOf(fileOrders()))
        val online = DatasetCatalogSubscriber(
            onlineDatasets,
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { reads.removeFirst() },
            clock = fixedClock,
        )
        online.sync().assert().isEqualTo(1)
        onlineDatasets[orders]!!.unavailable.assert().isNull()
        onlineDatasets[orders]!!.title.assert().isNull()

        online.sync().assert().isEqualTo(1)
        onlineDatasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        online.appliedCount.assert().isZero()
        online.refused.keys.assert().containsExactly(orders)

        // Restart during catalog outage: LKG must keep orders unavailable instead of serving the local file live.
        val restartedDatasets = QueryDatasets(listOf(fileOrders()))
        var unreachable = true
        val recoveryFeed = PublicationFeed(
            channel = options.channel,
            cursor = 44L,
            incremental = false,
            datasets = canaryFeed().datasets.map { it.copy(status = STATUS_RETIRED) },
        )
        val restarted = DatasetCatalogSubscriber(
            restartedDatasets,
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient {
                if (unreachable) throw IOException("catalog down")
                CatalogFeedReading.Read(recoveryFeed)
            },
            clock = fixedClock,
        )
        restarted.initialSync()
        restarted.servingLkg.assert().isTrue()
        restartedDatasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        // It reports what the node did before it: no publication applied, and why.
        restarted.appliedCount.assert().isZero()
        restarted.refused.keys.assert().containsExactly(orders)

        // Once the catalog returns and retires orders, the local file dataset is restored.
        unreachable = false
        restarted.sync().assert().isEqualTo(1)
        restartedDatasets[orders]!!.unavailable.assert().isNull()
        restartedDatasets[orders]!!.title.assert().isEqualTo("From File")
        restarted.refused.assert().isEmpty()
    }

    /** What a listener keeps a withheld dataset from: being shown unavailable, or leaving where it takes none. */
    enum class Kept { UNCOMMITTED, DROP_REFUSED, DROP_UNCOMMITTED }

    private fun CopiedNode.hinder(kept: Kept) {
        val hindrance = IllegalStateException("hindered")
        refuses = { change ->
            val removed = change is QueryDatasetChange.Removed
            val dropped = !removed && change.dataset.unavailable != null && kept != Kept.UNCOMMITTED
            hindrance.takeIf { dropped || removed && kept == Kept.DROP_REFUSED }
        }
        fails = { hindrance.takeIf { kept != Kept.DROP_REFUSED } }
    }

    @ParameterizedTest
    @EnumSource(Kept::class)
    fun `catalog-first keeps a withheld dataset's file from a restart, though a listener has yet to follow`(
        kept: Kept,
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        listOf(PublicationNews.UNAVAILABLE, PublicationNews.UNDECODABLE, PublicationNews.UNREAD).forEach { news ->
            val node = CopiedNode(tempDir.resolve(news.name), listOf(fileOrders()))
            node.catalog.all = listOfNotNull(PublicationNews.V1.publication)
            node.subscriber.sync().assert().describedAs("$news").isEqualTo(1)

            node.hinder(kept)
            node.catalog.all = listOfNotNull(news.publication)
            if (news == PublicationNews.UNREAD) {
                node.catalog.unread = listOf(UnreadPublication(orders, "unsupported schema"))
            }
            node.subscriber.sync().assert().describedAs("$news").isEqualTo(0)
            node.subscriber.failedCommits.keys.assert().describedAs("$news").containsExactly(orders)

            val restarted = QueryDatasets(listOf(fileOrders()))
            val offline = node.restartedOver(restarted)
            restarted[orders]!!.unavailable.assert().describedAs("$news").isNotNull()
            offline.appliedCount.assert().describedAs("$news").isEqualTo(if (news == PublicationNews.UNREAD) 0 else 1)
            (orders in offline.refused).assert().describedAs("$news").isEqualTo(news != PublicationNews.UNAVAILABLE)
        }
    }

    @Test
    fun `catalog-first restarts with the publication a listener has yet to follow, not with the file's dataset`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir, listOf(fileOrders()))
        node.hinder(Kept.UNCOMMITTED)
        node.catalog.all = listOfNotNull(PublicationNews.V2.publication)
        node.subscriber.sync().assert().isEqualTo(0)
        node.saved().assert().isEqualTo(mapOf("orders" to 2))

        val restarted = QueryDatasets(listOf(fileOrders()))
        node.restartedOver(restarted).appliedCount.assert().isEqualTo(1)
        restarted[orders]!!.title.assert().isEqualTo(conformanceTitle(2))
    }

    @Test
    fun `a copy that holds a publication that did not read should be written again as the changes come`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        node.save(
            PublicationUpdate.Unreadable(orders, "unsupported schema").saved()!!,
            shopPublication("items"),
        )
        node.subscriber.initialSync()
        node.subscriber.appliedCount.assert().isEqualTo(1)
        node.subscriber.refused.keys.assert().containsExactly(orders)

        node.catalog.changed = listOf(shopPublication("lines"))
        node.subscriber.sync().assert().isEqualTo(1)
        node.saved().assert().isEqualTo(mapOf("orders" to 0, "items" to 1, "lines" to 1))
        node.restartedOver(QueryDatasets()).refused.keys.assert().containsExactly(orders)
    }

    @Test
    fun `an initial sync that fails once the node has synced should not bring back an older copy`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        // One publication names no dataset, so what the node serves is not saved over the copy.
        node.catalog.all = listOf(shopPublication("orders", version = 2))
        node.catalog.unnamed = 1
        node.subscriber.sync().assert().isEqualTo(1)
        node.saved().assert().isEqualTo(mapOf("orders" to 1, "items" to 1))

        node.catalog.down = true
        node.subscriber.initialSync()
        node.served().assert().containsExactly("orders")
        node.datasets[orders]!!.title.assert().isEqualTo("orders v2")
        node.subscriber.servingLkg.assert().isFalse()
        node.subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        datasetCatalogHealth(node.subscriber).status.assert().isEqualTo(Status("DEGRADED"))
    }

    @Test
    fun `a valid publication carrying the unreadable message text round-trips through LKG as published`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val node = CopiedNode(tempDir)
        val validUnavailable = shopPublication("orders", version = 2)
            .copy(unavailable = DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        node.catalog.all = listOf(validUnavailable)
        node.subscriber.sync().assert().isEqualTo(1)
        node.subscriber.appliedCount.assert().isEqualTo(1)
        node.subscriber.refused.assert().isEmpty()

        val restartedDatasets = QueryDatasets()
        val restarted = node.restartedOver(restartedDatasets)
        restarted.appliedCount.assert().isEqualTo(1)
        restarted.refused.assert().isEmpty()
        restartedDatasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        restartedDatasets[orders]!!.title.assert().isEqualTo("orders v2")
        node.saved().assert().isEqualTo(mapOf("orders" to 2))
    }
}
