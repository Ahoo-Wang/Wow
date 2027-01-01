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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/** Each publication of the catalog's feed is read on its own (#10158). */
class CatalogFeedPublicationsTest {
    @Test
    fun `a publication that does not read is refused under its name, and the rest of the feed is served (#10158)`(
        @TempDir tempDir: Path,
    ) {
        val lines = DatasetName.of("shop", "lines")
        val totals = DatasetName.of("shop", "totals")
        val unreadable = """{"name":"shop.lines","context":"shop","dataset":"lines","catalogVersion":"two"}"""
        val nullItem = descriptorJson("totals", 1).replace(""""accessSources":[]""", """"accessSources":[null]""")
        val nameless = """{"name":"shop.","context":" ","dataset":"x"}"""
        val responseBody = AtomicReference(
            feedJson(
                1000L,
                datasetsJson = listOf(descriptorJson("orders", 1), unreadable, nullItem, nameless).joinToString(",")
            ),
        )
        withCatalogServer(responseBody) { port ->
            val options = testOptions(port, tempDir.resolve("catalog-lkg.json")).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()

            subscriber.synced.assert().isTrue()
            // One of them names no dataset: the feed does not say which datasets are gone.
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_FEED_INCOMPLETE)
            datasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("Orders v1")
            subscriber.refused.keys.assert().containsExactlyInAnyOrder(lines, totals)
            subscriber.refused.getValue(totals).assert().contains("holds null")
            listOf(lines, totals).forEach {
                datasets[it]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
            }

            // One it reads serves the name again; one gone from a full feed leaves it.
            responseBody.set(feedJson(1001L, datasetsJson = descriptorJson("lines", 2)))
            subscriber.sync()
            subscriber.degraded.assert().isNull()
            datasets[lines]!!.unavailable.assert().isNull()
            datasets[lines]!!.title.assert().isEqualTo("Orders v2")
            datasets[totals].assert().isNull()
            subscriber.refused.assert().isEmpty()
        }
    }

    @Test
    fun `a null in a map, a list that is none, a retirement and a name served before are each read as they say`(
        @TempDir tempDir: Path,
    ) {
        val orders = DatasetName.of("shop", "orders")
        val lines = DatasetName.of("shop", "lines")
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        withCatalogServer(responseBody) { port ->
            val options = testOptions(port, tempDir.resolve("catalog-lkg.json")).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isNull()

            // A null among the fields: the name served before is served unavailable, with what protected it.
            val nullField = descriptorJson("orders", 2).replace(""""fields":{""", """"fields":{"x":null,""")
            responseBody.set(
                feedJson(1001L, datasetsJson = listOf(nullField, descriptorJson("lines", 1)).joinToString(","))
            )
            subscriber.sync()
            subscriber.degraded.assert().isNull()
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
            datasets[orders]!!.title.assert().isEqualTo("Orders v1")
            subscriber.refused.keys.assert().containsExactly(orders)

            // A feed whose list of datasets is none fails the sync, and every dataset stays as it was.
            responseBody.set("""{"channel":"stable","cursor":1002,"incremental":false,"datasets":{},"next":null}""")
            runCatching { subscriber.sync() }.isFailure.assert().isTrue()
            datasets[lines].assert().isNotNull()

            // A retirement is taken though the rest of it does not read.
            val retired = """{"name":"shop.lines","context":"shop","dataset":"lines","status":"RETIRED","catalogVersion":"x"}"""
            responseBody.set(
                feedJson(1003L, datasetsJson = listOf(descriptorJson("orders", 3), retired).joinToString(","))
            )
            subscriber.sync()
            datasets[lines].assert().isNull()
            datasets[orders]!!.title.assert().isEqualTo("Orders v3")
            subscriber.refused.assert().isEmpty()
        }
    }

    @Test
    fun `the feed is read publication by publication, its own fields as a whole`() {
        fun read(json: String) = CatalogFeedReading.read(json.toByteArray())
        assertThrows<IllegalStateException> { read("[]") }
        read(
            """{"channel":"stable","cursor":7,"incremental":false,"datasets":[],"next":null}""",
        ).let { (feed, unread) ->
            feed.cursor.assert().isEqualTo(7L)
            feed.datasets.assert().isEmpty()
            unread.assert().isEmpty()
        }
        val nested = descriptorJson("totals", 1).replace(""""accessSources":[]""", """"accessSources":[{"x":[null]}]""")
        val numbered = """{"name":"shop.x","context":1,"dataset":"x"}"""
        val unnamed = """{"name":"shop.x","context":"shop"}"""
        val invalidName = """{"name":"shop.1bad","context":"shop","dataset":"1bad"}"""
        read(
            feedJson(1L, datasetsJson = listOf(nested, numbered, unnamed, invalidName).joinToString(","))
        ).let { (feed, unread, leftOut) ->
            feed.datasets.assert().isEmpty()
            unread.map { it.name }.assert().containsExactly(DatasetName.of("shop", "totals"))
            leftOut.assert().isEqualTo(3)
        }
    }

    @Test
    fun `a publication that does not read is refused by the file's precedence, and a listener's refusal serves nothing`():
        Unit = runBlocking {
        val orders = DatasetName.of("shop", "orders")
        val unread = listOf(UnreadPublication(orders, "a value of another type"))
        val feed = PublicationFeed(channel = "stable", cursor = 1L)
        fun subscriber(datasets: QueryDatasets, precedence: DatasetPrecedence) = DatasetCatalogSubscriber(
            datasets,
            DatasetCatalogOptions(endpoint = "http://catalog", precedence = precedence),
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(feed, unread) },
        )
        fun fromFile() = QueryDatasets().apply {
            put(
                QueryDataset.of(orders) {
                    tenant("tenant_id")
                    title("From File")
                    field("tenant_id") {}
                },
            )
        }
        // File-first: the file's dataset, and no refusal listed.
        fromFile().let { datasets ->
            subscriber(datasets, DatasetPrecedence.FILE_FIRST).apply { sync() }.refused.assert().isEmpty()
            datasets[orders]!!.unavailable.assert().isNull()
        }
        // Reject-conflict: listed, and the file's dataset served.
        fromFile().let { datasets ->
            subscriber(datasets, DatasetPrecedence.REJECT_CONFLICT).apply { sync() }.refused.keys.assert()
                .containsExactly(orders)
            datasets[orders]!!.title.assert().isEqualTo("From File")
        }
        // Catalog-first: the name served unavailable, once, however often the feed says it.
        fromFile().let { datasets ->
            val catalogFirst = subscriber(datasets, DatasetPrecedence.CATALOG_FIRST)
            catalogFirst.sync().assert().isEqualTo(1)
            catalogFirst.sync().assert().isEqualTo(0)
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        }
        // A listener that refuses the unavailable dataset too: nothing is served under the name.
        listOf<(DatasetName) -> Unit>({ check(it != orders) }, { require(it != orders) }).forEach { refuse ->
            val datasets = QueryDatasets()
            datasets.listen(
                object : me.ahoo.wow.query.dataset.QueryDatasetListener {
                    override fun validate(change: me.ahoo.wow.query.dataset.QueryDatasetChange) =
                        refuse(change.dataset.name)

                    override fun apply(change: me.ahoo.wow.query.dataset.QueryDatasetChange) = Unit
                },
            )
            subscriber(datasets, DatasetPrecedence.CATALOG_FIRST).apply { sync() }.refused.keys.assert()
                .containsExactly(orders)
            datasets[orders].assert().isNull()
        }
    }

    @Test
    fun `an unread publication repeated across idle polls writes the LKG file at most once`(@TempDir tempDir: Path):
        Unit = runBlocking {
        val unread = """{"name":"shop.lines","context":"shop","dataset":"lines","catalogVersion":"two"}"""
        val responseBody = AtomicReference(
            feedJson(1000L, datasetsJson = listOf(descriptorJson("orders", 1), unread).joinToString(",")),
        )
        withCatalogServer(responseBody) { port ->
            val lkgBase = tempDir.resolve("catalog-lkg.json")
            val options = testOptions(port, lkgBase)
            val lkgFile = DatasetCatalogLkgStore.pathFor(lkgBase, options)
            val subscriber = DatasetCatalogSubscriber(QueryDatasets(), options, launch = testCatalogLaunch)
            subscriber.sync()
            val firstModified = java.nio.file.Files.getLastModifiedTime(lkgFile)
            val sentinel = java.nio.file.attribute.FileTime.fromMillis(1_000_000L)
            java.nio.file.Files.setLastModifiedTime(lkgFile, sentinel)
            // Repeat the same unreadable publication on incremental polls: LKG must not be rewritten.
            responseBody.set(feedJson(1000L, incremental = true, datasetsJson = unread))
            subscriber.sync().assert().isEqualTo(0)
            subscriber.sync().assert().isEqualTo(0)
            java.nio.file.Files.getLastModifiedTime(lkgFile).assert().isEqualTo(sentinel)
            firstModified.assert().isNotNull()
        }
    }

    @Test
    fun `unreadable publication reason records exception class without echoing raw parser text or payload values`() {
        val marker = "SECRET-FEED-VALUE-8821"
        val bad = """{"name":"shop.lines","context":"shop","dataset":"lines","catalogVersion":"$marker"}"""
        val read = CatalogFeedReading.read(feedJson(1L, datasetsJson = bad).toByteArray())
        read.unread.assert().hasSize(1)
        val reason = read.unread.single().reason
        reason.assert().doesNotContain(marker).startsWith("tools.jackson.")
    }

    @Test
    fun `parseFailureReason formats line-column, line, byte offset, char offset, and locationless failures`() {
        fun failure(loc: tools.jackson.core.TokenStreamLocation?) =
            object : tools.jackson.core.JacksonException("secret-text", loc, null) {}

        val unknown = tools.jackson.core.io.ContentReference.unknown()
        parseFailureReason(failure(tools.jackson.core.TokenStreamLocation(unknown, 10L, 5L, 2, 7)))
            .assert().endsWith(" at line 2, column 7").doesNotContain("secret-text")
        parseFailureReason(failure(tools.jackson.core.TokenStreamLocation(unknown, -1L, -1L, 4, -1)))
            .assert().endsWith(" at line 4").doesNotContain("secret-text")
        parseFailureReason(failure(tools.jackson.core.TokenStreamLocation(unknown, -1L, -1L, -1, 5)))
            .assert().endsWith(" at column 5").doesNotContain("char offset -1").doesNotContain("secret-text")
        parseFailureReason(failure(tools.jackson.core.TokenStreamLocation(unknown, 42L, -1L, -1, -1)))
            .assert().endsWith(" at byte offset 42").doesNotContain("secret-text")
        parseFailureReason(failure(tools.jackson.core.TokenStreamLocation(unknown, -1L, 19L, -1, -1)))
            .assert().endsWith(" at char offset 19").doesNotContain("secret-text")
        parseFailureReason(failure(tools.jackson.core.TokenStreamLocation.NA))
            .assert().doesNotContain(" at ").doesNotContain("secret-text")
        parseFailureReason(failure(null))
            .assert().doesNotContain(" at ").doesNotContain("secret-text")
        parseFailureReason(IllegalStateException("secret-text"))
            .assert().isEqualTo(IllegalStateException::class.java.name)
    }

    @Test
    fun `malformed feed body and malformed feed envelope throw value-free exceptions without echoing payload text`() {
        val bodyMarker = "SECRET-FEED-BODY-9021"
        val bodyError = assertThrows<IllegalStateException> {
            CatalogFeedReading.read("""{"broken": $bodyMarker}""".toByteArray())
        }
        bodyError.message.assert().doesNotContain(bodyMarker).contains("tools.jackson.")
        bodyError.cause.assert().isNull()

        val envelopeMarker = "SECRET-ENVELOPE-9022"
        val envelopeError = assertThrows<IllegalStateException> {
            CatalogFeedReading.read("""{"channel":"stable","cursor":"$envelopeMarker","datasets":[]}""".toByteArray())
        }
        envelopeError.message.assert().doesNotContain(envelopeMarker).contains("tools.jackson.")
        envelopeError.cause.assert().isNull()
    }

    @Test
    fun `overflowing float exponent in feed body throws value-free IllegalStateException (#11491)`() {
        val overflowingToken = "1e2147483648"
        val payloads = listOf(
            "top-level" to """{"datasets":[],"n":$overflowingToken}""",
            "nested-publication" to
                """{"channel":"stable","cursor":1,"datasets":[{"name":"shop.orders","context":"shop","dataset":"orders","extra":$overflowingToken}]}""",
        )
        payloads.forEach { (label, json) ->
            val error = assertThrows<IllegalStateException> {
                CatalogFeedReading.read(json.toByteArray())
            }
            error.message.assert().describedAs(label)
                .doesNotContain(overflowingToken)
                .contains("tools.jackson.")
                .contains("line 1, column ")
            error.cause.assert().describedAs(label).isNull()
        }
    }

    @Test
    fun `unknown or non-string status values isolate only that publication as unread while NEEDS_REVISION is read`() {
        fun withStatus(dataset: String, statusJson: String): String =
            descriptorJson(dataset, 1).replace(""""status":"PUBLISHED"""", """"status":$statusJson""")

        val badStatuses = listOf(
            "num" to "123",
            "flag" to "true",
            "obj" to "{}",
            "arr" to "[]",
            "nil" to "null",
            "lower" to "\"retired\"",
            "archived" to "\"ARCHIVED\"",
            "blank" to "\"\"",
        ).map { (dataset, statusJson) -> withStatus(dataset, statusJson) }
        val omittedStatus = descriptorJson("omitted", 1).replace(""""status":"PUBLISHED",""", "")
        val needsRevision = descriptorJson("rev", 1, status = STATUS_NEEDS_REVISION)
        val retiredBroken = """{"name":"shop.gone","context":"shop","dataset":"gone","status":"RETIRED","catalogVersion":"bad"}"""
        val json = feedJson(
            500L,
            datasetsJson = (listOf(descriptorJson("orders", 1), omittedStatus, needsRevision, retiredBroken) + badStatuses)
                .joinToString(","),
        )
        val read = CatalogFeedReading.read(json.toByteArray())
        read.feed.datasets.map { it.dataset to it.status }.assert().containsExactly(
            "orders" to STATUS_PUBLISHED,
            "omitted" to STATUS_PUBLISHED,
            "rev" to STATUS_NEEDS_REVISION,
            "gone" to STATUS_RETIRED,
        )
        read.unread.map { it.name.name }.assert().containsExactly(
            "num",
            "flag",
            "obj",
            "arr",
            "nil",
            "lower",
            "archived",
            "blank",
        )
        read.unread.all { it.reason == "unsupported publication status" }.assert().isTrue()
    }

    @Test
    fun `combining multiple feed pages lets later pages supersede earlier publications, retirements, and unread entries`() {
        val a = DatasetName.of("shop", "a")
        val b = DatasetName.of("shop", "b")
        val c = DatasetName.of("shop", "c")
        val d = DatasetName.of("shop", "d")
        val e = DatasetName.of("shop", "e")
        val page1 = CatalogFeedReading.Read(
            feed = PublicationFeed(
                channel = "stable",
                cursor = 200L,
                incremental = true,
                datasets = listOf(
                    shopPublication("a", version = 1),
                    shopPublication("b", version = 1, status = STATUS_RETIRED),
                    shopPublication("d", version = 1),
                    shopPublication("e", version = 1),
                ),
                next = "p2",
            ),
            unread = listOf(UnreadPublication(c, "bad v1")),
            unnamed = 1,
        )
        val page2 = CatalogFeedReading.Read(
            feed = PublicationFeed(
                channel = "stable",
                cursor = 150L,
                incremental = true,
                datasets = listOf(
                    shopPublication("a", version = 2, status = STATUS_RETIRED),
                    shopPublication("b", version = 2),
                    shopPublication("c", version = 2),
                ),
                next = null,
            ),
            unread = listOf(UnreadPublication(d, "bad v2")),
            unnamed = 2,
        )
        val combined = CatalogFeedReading.whole(listOf(page1, page2))
        combined.feed.cursor.assert().isEqualTo(150L)
        combined.feed.next.assert().isNull()
        combined.unnamed.assert().isEqualTo(3)
        combined.feed.datasets.map { Triple(it.datasetName, it.catalogVersion, it.status) }.assert().containsExactly(
            Triple(e, 1, STATUS_PUBLISHED),
            Triple(a, 2, STATUS_RETIRED),
            Triple(b, 2, STATUS_PUBLISHED),
            Triple(c, 2, STATUS_PUBLISHED),
        )
        combined.unread.assert().containsExactly(UnreadPublication(d, "bad v2"))
    }
}
