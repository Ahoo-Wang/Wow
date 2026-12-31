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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest
import co.elastic.clients.elasticsearch.core.ClosePointInTimeResponse
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.OpenPointInTimeResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import org.apache.hc.core5.http.ContentTooLongException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.function.Function
import kotlin.time.TestTimeSource

/**
 * Unit tests for [ElasticsearchPagedRewrite] (#8959): PIT + `search_after` paging, skipping HTTP 400 refused
 * documents and HTTP 409 conflicts, retrying transient failures in place, rate limiting, stopping when superseded, and
 * writing through the alias alone, so that an index deleted meanwhile is not created again (#11672).
 */
class ElasticsearchPagedRewriteTest {
    private val nodes = JsonNodeFactory.instance

    private fun hitOf(
        id: String?,
        sortVal: Long,
        seqNo: Long? = sortVal,
        primaryTerm: Long? = 1L,
        withSource: Boolean = true,
    ): Hit<ObjectNode> = Hit.of { b ->
        b.index(INDEX).sort(listOf(FieldValue.of(sortVal)))
        id?.let { b.id(it) }
        seqNo?.let { b.seqNo(it) }
        primaryTerm?.let { b.primaryTerm(it) }
        if (withSource) b.source(nodes.objectNode().put("id", id ?: "none"))
        b
    }

    private fun pageOf(
        hits: List<Hit<ObjectNode>>,
        pitId: String = "pit-next",
        timedOut: Boolean = false,
        failedShards: Int = 0,
    ): SearchResponse<ObjectNode> = SearchResponse.of { res ->
        res.took(1)
            .timedOut(timedOut)
            .pitId(pitId)
            .shards { it.total(1).successful(1 - failedShards).failed(failedShards) }
            .hits { it.hits(hits) }
    }

    private fun bulkItem(id: String, status: Int, type: String? = null, reason: String? = null): BulkResponseItem =
        BulkResponseItem.of { b ->
            b.index(INDEX).id(id).status(status).operationType(OperationType.Index)
            if (type != null) {
                b.error(ErrorCause.of { e -> e.type(type).reason(reason ?: type) })
            }
            b
        }

    private fun bulkOf(vararg items: BulkResponseItem): BulkResponse =
        BulkResponse.of { b -> b.took(1).errors(items.any { it.error() != null }).items(items.toList()) }

    private fun mockClient(
        pages: List<SearchResponse<ObjectNode>>,
        bulks: List<BulkResponse> = emptyList(),
        refreshFailed: Int = 0,
        capturedSearches: MutableList<SearchRequest> = mutableListOf(),
        capturedBulks: MutableList<BulkRequest> = mutableListOf(),
        refreshed: MutableList<String> = mutableListOf(),
    ): ElasticsearchAsyncClient {
        val pageQueue = ArrayDeque(pages)
        val bulkQueue = ArrayDeque(bulks)
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
                val request = firstArg<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()
                refreshed += request.apply(RefreshRequest.Builder()).build().index()
                CompletableFuture.completedFuture(
                    RefreshResponse.of {
                        it.shards { s -> s.total(1).successful(1 - refreshFailed).failed(refreshFailed) }
                    },
                )
            }
        }
        return mockk {
            every { indices() } returns indices
            every { openPointInTime(any<OpenPointInTimeRequest>()) } returns
                CompletableFuture.completedFuture(
                    mockk<OpenPointInTimeResponse> { every { id() } returns "pit-1" },
                )
            every { closePointInTime(any<ClosePointInTimeRequest>()) } returns
                CompletableFuture.completedFuture(ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) })
            every { search(any<SearchRequest>(), ObjectNode::class.java) } answers {
                capturedSearches += firstArg<SearchRequest>()
                CompletableFuture.completedFuture(pageQueue.removeFirst())
            }
            every { bulk(any<BulkRequest>()) } answers {
                capturedBulks += firstArg<BulkRequest>()
                CompletableFuture.completedFuture(bulkQueue.removeFirst())
            }
        }
    }

    @Test
    fun `pages across multiple batches, skips 400 refused and 409 conflicts, caps samples, and throttles`(): Unit =
        runBlocking {
            val pages = listOf(
                pageOf(listOf(hitOf("d1", 1), hitOf("d2", 2))),
                pageOf(listOf(hitOf("d3", 3), hitOf("d4", 4, seqNo = null, primaryTerm = null))),
                pageOf(listOf(hitOf("d5", 5))),
            )
            val bulks = listOf(
                bulkOf(
                    bulkItem("d1", 200),
                    bulkItem("d2", 400, "mapper_parsing_exception", "object for keyword"),
                ),
                bulkOf(
                    bulkItem("d3", 409, "version_conflict_engine_exception", "conflict"),
                    bulkItem("d4", 400, "mapper_parsing_exception", "second bad"),
                ),
                bulkOf(
                    bulkItem("d5", 200),
                ),
            )
            val searches = mutableListOf<SearchRequest>()
            val bulkReqs = mutableListOf<BulkRequest>()
            val pauses = mutableListOf<Long>()
            val client = mockClient(pages, bulks, capturedSearches = searches, capturedBulks = bulkReqs)
            val time = TestTimeSource()
            val pager = ElasticsearchPagedRewrite(
                client = client,
                rewriteRate = 10,
                pageSize = 2,
                maxReportedRefused = 1,
                timeSource = time,
                pause = { pauses += it },
            )

            val result = pager.rewrite(INDEX)

            result.completed.assert().isTrue()
            result.updated.assert().isEqualTo(2L)
            result.conflicts.assert().isEqualTo(1L)
            result.refusedCount.assert().isEqualTo(2L)
            result.refusedSamples.size.assert().isEqualTo(1)
            result.describeRefused().assert()
                .isEqualTo("document [d2] (status 400, mapper_parsing_exception); and 1 more")
            searches.size.assert().isEqualTo(3)
            searches[0].searchAfter().assert().isEmpty()
            searches[1].searchAfter().assert().isNotEmpty()
            bulkReqs.size.assert().isEqualTo(3)
            // Through the alias, never the concrete index a hit was read from (#11672).
            bulkReqs.assert().allSatisfy {
                it.index().assert().isEqualTo(INDEX)
                it.requireAlias().assert().isTrue()
            }
            // Rate 10/s with 2 docs per full page -> 200ms throttle after each full page (pages 1 & 2, not last).
            pauses.assert().containsExactly(200L, 200L)
            verify(exactly = 1) { client.closePointInTime(any<ClosePointInTimeRequest>()) }
        }

    @Test
    fun `throttle does not pause when a page already took longer than the target interval`(): Unit = runBlocking {
        val slowTime = TestTimeSource()
        val slowPauses = mutableListOf<Long>()
        val slowClient = mockClient(
            pages = listOf(pageOf(listOf(hitOf("d1", 1), hitOf("d2", 2))), pageOf(emptyList())),
            bulks = listOf(bulkOf(bulkItem("d1", 200), bulkItem("d2", 200))),
        )
        every { slowClient.bulk(any<BulkRequest>()) } answers {
            slowTime += kotlin.time.Duration.parse("500ms")
            CompletableFuture.completedFuture(bulkOf(bulkItem("d1", 200), bulkItem("d2", 200)))
        }
        ElasticsearchPagedRewrite(
            client = slowClient,
            rewriteRate = 10,
            pageSize = 2,
            timeSource = slowTime,
            pause = { slowPauses += it },
        ).rewrite(INDEX).completed.assert().isTrue()
        slowPauses.assert().isEmpty()
    }

    @Test
    fun `a pause a low rate makes long is cut, so the caller is asked between its parts whether to go on (#10755)`(): Unit =
        runBlocking {
            // Seventy documents at one a second hold the next page back for longer than a claim goes without a renewal.
            fun client() = mockClient(
                pages = listOf(pageOf((1L..70L).map { hitOf("d$it", it) }), pageOf(emptyList())),
                bulks = listOf(bulkOf(*(1..70).map { bulkItem("d$it", 200) }.toTypedArray())),
            )
            val pauses = mutableListOf<Long>()
            fun pager() = ElasticsearchPagedRewrite(
                client = client(),
                rewriteRate = 1,
                pageSize = 70,
                timeSource = TestTimeSource(),
                pause = { pauses += it },
            )

            var asked = 0
            pager().rewrite(INDEX) { ++asked > 0 }.completed.assert().isTrue()
            pauses.assert().containsExactly(30_000L, 30_000L, 10_000L)
            // Before each of the two pages, and after each full part of the pause between them.
            asked.assert().isEqualTo(4)

            // Another node took the rewrite over during the pause: the next page is not read.
            pauses.clear()
            asked = 0
            val stopped = pager().rewrite(INDEX) { ++asked < 3 }
            stopped.completed.assert().isFalse()
            stopped.updated.assert().isEqualTo(70L)
            pauses.assert().containsExactly(30_000L, 30_000L)
        }

    @Test
    fun `handles empty index, hits without id or source, unlimited rate, and early stop when superseded`(): Unit =
        runBlocking {
            val emptyClient = mockClient(listOf(pageOf(emptyList())))
            val emptyResult = ElasticsearchPagedRewrite(emptyClient, rewriteRate = -1, pageSize = 2).rewrite(INDEX)
            emptyResult.assert().isEqualTo(PagedRewriteResult(completed = true))

            // Hits with missing id or missing source produce no bulk call.
            val sourcelessClient = mockClient(
                listOf(pageOf(listOf(hitOf(null, 1), hitOf("no-src", 2, withSource = false)))),
            )
            ElasticsearchPagedRewrite(sourcelessClient, rewriteRate = -1, pageSize = 5).rewrite(INDEX)
                .assert().isEqualTo(PagedRewriteResult(completed = true))
            verify(exactly = 0) { sourcelessClient.bulk(any<BulkRequest>()) }

            // Early stop when active() becomes false on page 2.
            val activeClient = mockClient(
                pages = listOf(pageOf(listOf(hitOf("d1", 1), hitOf("d2", 2)))),
                bulks = listOf(bulkOf(bulkItem("d1", 200), bulkItem("d2", 200))),
            )
            var checks = 0
            val stopped = ElasticsearchPagedRewrite(activeClient, rewriteRate = -1, pageSize = 2)
                .rewrite(INDEX) { ++checks == 1 }
            stopped.completed.assert().isFalse()
            stopped.updated.assert().isEqualTo(2L)
            verify(exactly = 1) { activeClient.closePointInTime(any<ClosePointInTimeRequest>()) }
        }

    @Test
    fun `throws on failed refresh, incomplete search, empty sort cursor, and invalid args`(): Unit = runBlocking {
        assertThrows<IllegalArgumentException> {
            ElasticsearchPagedRewrite(mockClient(emptyList()), pageSize = 0)
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchPagedRewrite(mockClient(emptyList()), pageSize = DEFAULT_SEARCH_BATCH_SIZE + 1)
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchPagedRewrite(mockClient(emptyList()), maxReportedRefused = 0)
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchPagedRewrite(mockClient(emptyList()), maxBulkBytes = 0)
        }
        assertThrows<IllegalStateException> {
            ElasticsearchPagedRewrite(mockClient(emptyList(), refreshFailed = 1)).rewrite(INDEX)
        }
        assertThrows<StorageUnavailableException> {
            val pages = List(ElasticsearchPagedRewrite.MAX_TRANSIENT_ATTEMPTS) { pageOf(emptyList(), timedOut = true) }
            ElasticsearchPagedRewrite(mockClient(pages), pause = {}).rewrite(INDEX)
        }
        assertThrows<StorageUnavailableException> {
            val pages = List(ElasticsearchPagedRewrite.MAX_TRANSIENT_ATTEMPTS) { pageOf(emptyList(), failedShards = 1) }
            ElasticsearchPagedRewrite(mockClient(pages), pause = {}).rewrite(INDEX)
        }
        val noSortHit = Hit.of<ObjectNode> { it.index(INDEX).id("d1").source(nodes.objectNode()) }
        assertThrows<IllegalStateException> {
            ElasticsearchPagedRewrite(
                mockClient(listOf(pageOf(listOf(noSortHit))), listOf(bulkOf(bulkItem("d1", 200)))),
                pageSize = 1,
            ).rewrite(INDEX)
        }

        // Sample formatting without overflow omits "; and N more".
        PagedRewriteResult(
            refusedCount = 1,
            refusedSamples = listOf(RefusedDocument("x", 400, "mapper")),
        ).describeRefused().assert().isEqualTo("document [x] (status 400, mapper)")
    }

    @Test
    fun `a missing alias stops the rewrite at once, as the answer that the index does not exist (#11672)`(): Unit =
        runBlocking {
            val client = mockClient(
                pages = listOf(pageOf(listOf(hitOf("d1", 1), hitOf("d2", 2)))),
                bulks = listOf(
                    bulkOf(
                        bulkItem("d1", 404, "index_not_found_exception", "no such index and require_alias is true"),
                        bulkItem("d2", 404, "index_not_found_exception"),
                    ),
                ),
            )

            val failure = assertThrows<ElasticsearchException> {
                ElasticsearchPagedRewrite(client, rewriteRate = -1, pageSize = 2).rewrite(INDEX)
            }

            ElasticsearchFailures.isIndexNotFound(failure).assert().isTrue()
            failure.status().assert().isEqualTo(404)
            // Neither the page nor the scan is tried again: only the point in time is closed.
            verify(exactly = 1) {
                client.search(any<SearchRequest>(), ObjectNode::class.java)
                client.bulk(any<BulkRequest>())
                client.closePointInTime(any<ClosePointInTimeRequest>())
            }

            // A document missing for any other reason is a failure of the page, not of the index.
            val other = mockClient(
                pages = listOf(pageOf(listOf(hitOf("d1", 1)))),
                bulks = listOf(bulkOf(bulkItem("d1", 404, "document_missing_exception"))),
            )
            assertThrows<IllegalStateException> {
                ElasticsearchPagedRewrite(other, rewriteRate = -1, pageSize = 2).rewrite(INDEX)
            }.message.assert().contains("status 404", "document_missing_exception")
        }

    @Test
    fun `an index deleted before the scan, or between its pages, fails the rewrite as not found (#11672)`(): Unit =
        runBlocking {
            fun <T> gone(): CompletableFuture<T> = CompletableFuture.failedFuture(indexGone())
            val unrefreshed = mockClient(emptyList())
            val indices = unrefreshed.indices()
            every {
                indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>())
            } returns gone()
            val unopened = mockClient(emptyList())
            every { unopened.openPointInTime(any<OpenPointInTimeRequest>()) } returns gone()
            val unread = mockClient(emptyList())
            every { unread.search(any<SearchRequest>(), ObjectNode::class.java) } returns gone()

            listOf(unrefreshed, unopened, unread).forEach { client ->
                val failure = assertThrows<ElasticsearchException> {
                    ElasticsearchPagedRewrite(client, rewriteRate = -1, pageSize = 2).rewrite(INDEX)
                }
                ElasticsearchFailures.isIndexNotFound(failure).assert().isTrue()
                verify(exactly = 0) { client.bulk(any<BulkRequest>()) }
            }
            verify(exactly = 0) { unrefreshed.openPointInTime(any<OpenPointInTimeRequest>()) }
        }

    @Test
    fun `a rewrite that ended clean refreshes the index after it, and one that skipped or stopped does not`(): Unit =
        runBlocking {
            suspend fun refreshes(expected: Int, item: BulkResponseItem, goesOn: Boolean = true) {
                val refreshed = mutableListOf<String>()
                val pages = listOf(pageOf(listOf(hitOf("d1", 1))))
                val client = mockClient(pages, listOf(bulkOf(item)), refreshed = refreshed)
                ElasticsearchPagedRewrite(client, rewriteRate = -1, pageSize = 2).rewrite(INDEX) { goesOn }
                refreshed.assert().hasSize(expected).containsOnly(INDEX)
            }
            refreshes(2, bulkItem("d1", 200))
            refreshes(1, bulkItem("d1", 400, "mapper_parsing_exception"))
            refreshes(1, bulkItem("d1", 200), goesOn = false)
        }

    @Test
    fun `shrinks page size on ContentTooLongException and circuit breaker and scans until hits are below current size (#10754)`():
        Unit = runBlocking {
        val allHits = (1L..5L).map { hitOf("d$it", it) }
        val requestedSizes = mutableListOf<Int>()
        val client = mockClient(emptyList())
        var cursor = 0
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<SearchRequest>()
            val size = checkNotNull(req.size())
            requestedSizes += size
            when {
                size >= 20 -> CompletableFuture.failedFuture(
                    IOException(ContentTooLongException("entity content is too long [200] for buffer limit [100]")),
                )
                size > 2 -> CompletableFuture.failedFuture(
                    ElasticsearchException(
                        "es/search",
                        ErrorResponse.of { res ->
                            res.status(429).error { it.type("circuit_breaking_exception").reason("too much") }
                        },
                    ),
                )
                else -> {
                    val slice = allHits.drop(cursor).take(size)
                    cursor += slice.size
                    CompletableFuture.completedFuture(pageOf(slice))
                }
            }
        }
        every { client.bulk(any<BulkRequest>()) } answers {
            val ops = firstArg<BulkRequest>().operations()
            val items = ops.map { bulkItem(checkNotNull(it.index<ObjectNode>().id()), 200) }
            CompletableFuture.completedFuture(BulkResponse.of { it.took(1).errors(false).items(items) })
        }

        val pauses = mutableListOf<Long>()
        val result = ElasticsearchPagedRewrite(client, rewriteRate = -1, pageSize = 200, pause = { pauses += it })
            .rewrite(INDEX)
        result.completed.assert().isTrue()
        result.updated.assert().isEqualTo(5L)
        // 200 -> 20 (ContentTooLong) -> 2 (circuit breaker) -> scans 2, 2, 1 (does not stop early after 2 < 200!).
        requestedSizes.assert().containsExactly(200, 20, 2, 2, 2)
        // The breaker's 429 asks for a smaller page at once; the same page is not tried again.
        pauses.assert().isEmpty()

        // When size is already 1, ContentTooLongException is rethrown instead of looping.
        val singleTooLong = mockClient(emptyList())
        every { singleTooLong.search(any<SearchRequest>(), ObjectNode::class.java) } returns
            CompletableFuture.failedFuture(ContentTooLongException("single doc too long"))
        assertThrows<ContentTooLongException> {
            ElasticsearchPagedRewrite(singleTooLong, rewriteRate = -1, pageSize = 1).rewrite(INDEX)
        }
    }

    @Test
    fun `applyBulk splits a page into byte-bounded bulk chunks and accumulates outcomes across chunks (#10754)`():
        Unit = runBlocking {
        fun sizedHit(id: String, sortVal: Long, pad: Int): Hit<ObjectNode> = Hit.of { b ->
            b.index(INDEX).id(id).seqNo(sortVal).primaryTerm(1L).sort(listOf(FieldValue.of(sortVal)))
                .source(nodes.objectNode().put("id", id).put("pad", "x".repeat(pad)))
        }
        val h1 = sizedHit("d1", 1, 200)
        val h2 = sizedHit("d2", 2, 200)
        val h3 = sizedHit("d3", 3, 200)
        val huge = sizedHit("huge", 4, 1_500)
        val h5 = sizedHit("d5", 5, 200)
        val normalBytes = ElasticsearchBulk.entryBytes(h1.source(), h1.id()).toInt()
        // Allow at most 2 normal docs per _bulk request; `huge` runs alone.
        val maxBulkBytes = normalBytes * 2 + 32

        val capturedBulks = mutableListOf<BulkRequest>()
        val client = mockClient(
            pages = listOf(pageOf(listOf(h1, h2, h3, huge, h5))),
            bulks = listOf(
                bulkOf(bulkItem("d1", 200), bulkItem("d2", 400, "mapper_parsing_exception")),
                bulkOf(bulkItem("d3", 409, "version_conflict_engine_exception")),
                bulkOf(bulkItem("huge", 200)),
                bulkOf(bulkItem("d5", 400, "mapper_parsing_exception")),
            ),
            capturedBulks = capturedBulks,
        )

        val result = ElasticsearchPagedRewrite(
            client = client,
            rewriteRate = -1,
            pageSize = 10,
            maxReportedRefused = 1,
            maxBulkBytes = maxBulkBytes,
        ).rewrite(INDEX)

        result.completed.assert().isTrue()
        result.updated.assert().isEqualTo(2L)
        result.conflicts.assert().isEqualTo(1L)
        result.refusedCount.assert().isEqualTo(2L)
        result.refusedSamples.size.assert().isEqualTo(1)
        capturedBulks.map { it.requireAlias() }.distinct().assert().containsExactly(true)
        capturedBulks.map { req -> req.operations().map { it.index<ObjectNode>().id() } }.assert().containsExactly(
            listOf("d1", "d2"),
            listOf("d3"),
            listOf("huge"),
            listOf("d5"),
        )
    }

    /** A rewrite in pages of two whose requests are answered in turn as given, the last answer standing. */
    private inner class Scan(
        searches: List<CompletableFuture<SearchResponse<ObjectNode>>>,
        bulks: List<CompletableFuture<BulkResponse>>,
        refreshes: List<CompletableFuture<RefreshResponse>> = listOf(refreshed()),
        maxBulkBytes: Int = ElasticsearchBulk.DEFAULT_MAX_BYTES,
    ) {
        val searched = mutableListOf<SearchRequest>()
        val written = mutableListOf<BulkRequest>()
        val pauses = mutableListOf<Long>()
        private val client = mockClient(emptyList())
        private val indices = client.indices()
        private val rewrite = ElasticsearchPagedRewrite(
            client,
            rewriteRate = -1,
            pageSize = 2,
            pause = { pauses += it },
            maxBulkBytes = maxBulkBytes,
        )

        init {
            every { client.search(capture(searched), ObjectNode::class.java) } returnsMany searches
            every { client.bulk(capture(written)) } returnsMany bulks
            every {
                indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>())
            } returnsMany refreshes
        }

        /** The ids each `_bulk` wrote. */
        val writtenIds get() = written.map { bulk -> bulk.operations().map { it.index<ObjectNode>().id() } }

        suspend fun run(onPage: suspend () -> Boolean = { true }): PagedRewriteResult = try {
            rewrite.rewrite(INDEX, onPage)
        } finally {
            // However it ends, it reads one point in time: no page before a failure is read or written again.
            verify(exactly = 1) {
                client.openPointInTime(any<OpenPointInTimeRequest>())
                client.closePointInTime(any<ClosePointInTimeRequest>())
            }
        }

        fun verifyRefreshes(times: Int) = verify(exactly = times) {
            indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>())
        }
    }

    private fun <T> answered(value: T): CompletableFuture<T> = CompletableFuture.completedFuture(value)

    private fun <T> failed(failure: Throwable): CompletableFuture<T> = CompletableFuture.failedFuture(failure)

    private fun <T> refusedWith(status: Int, type: String): CompletableFuture<T> =
        failed(ElasticsearchException("es", ErrorResponse.of { it.status(status).error { e -> e.type(type) } }))

    private fun refreshed(): CompletableFuture<RefreshResponse> =
        answered(RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } })

    private fun page(vararg docs: Long) = answered(pageOf(docs.map { hitOf("d$it", it) }))

    /** A page of [docs] that Elasticsearch answered `200`, though it did not search all of them. */
    private fun incomplete(vararg docs: Long, pitId: String = "pit-next", timedOut: Boolean = false, failed: Int = 0) =
        answered(pageOf(docs.map { hitOf("d$it", it) }, pitId, timedOut, failed))

    private fun written(vararg docs: Int) = answered(bulkOf(*docs.map { bulkItem("d$it", 200) }.toTypedArray()))

    private val threePages get() = listOf(page(1, 2), page(3, 4), page(5))

    @Test
    fun `a document the cluster rejects for now is alone written again, and the one refused beside it counts once`():
        Unit = runBlocking {
        val scan = Scan(
            searches = threePages,
            bulks = listOf(
                written(1, 2),
                answered(
                    bulkOf(
                        bulkItem("d3", 400, "mapper_parsing_exception"),
                        bulkItem("d4", 429, "es_rejected_execution_exception"),
                    ),
                ),
                answered(bulkOf(bulkItem("d4", 503, "unavailable_shards_exception"))),
                written(4),
                written(5),
            ),
        )

        scan.run().assert().isEqualTo(
            PagedRewriteResult(
                updated = 4,
                refusedCount = 1,
                refusedSamples = listOf(RefusedDocument("d3", 400, "mapper_parsing_exception")),
            ),
        )

        scan.writtenIds.assert()
            .containsExactly(listOf("d1", "d2"), listOf("d3", "d4"), listOf("d4"), listOf("d4"), listOf("d5"))
        // Sent again as it was: through the alias, and only over the version the page read.
        scan.written.assert().allSatisfy { it.requireAlias().assert().isTrue() }
        scan.written[3].operations().single().index<ObjectNode>().ifSeqNo().assert().isEqualTo(4L)
        scan.searched.assert().hasSize(3)
        scan.pauses.assert().containsExactly(100L, 200L)
    }

    @Test
    fun `a page whose write fails as a whole is written again, and what had landed is a conflict`(): Unit =
        runBlocking {
            val scan = Scan(
                searches = threePages,
                bulks = listOf(
                    written(1, 2),
                    refusedWith(503, "cluster_block_exception"),
                    answered(
                        bulkOf(bulkItem("d3", 409, "version_conflict_engine_exception"), bulkItem("d4", 200)),
                    ),
                    written(5),
                ),
            )

            scan.run().assert().isEqualTo(PagedRewriteResult(updated = 4, conflicts = 1))

            scan.writtenIds.assert()
                .containsExactly(listOf("d1", "d2"), listOf("d3", "d4"), listOf("d3", "d4"), listOf("d5"))
            scan.searched.assert().hasSize(3)
            scan.pauses.assert().containsExactly(100L)
        }

    @Test
    fun `a page whose read fails for now is read again from where it was`(): Unit = runBlocking {
        val scan = Scan(
            searches = listOf(
                page(1, 2),
                failed(IOException("connection reset")),
                refusedWith(502, "bad_gateway"),
                page(3, 4),
                page(5),
            ),
            bulks = listOf(written(1, 2), written(3, 4), written(5)),
        )

        scan.run().assert().isEqualTo(PagedRewriteResult(updated = 5))

        val cursors = scan.searched.map { search -> search.searchAfter().map { it.longValue() } }
        cursors.assert().containsExactly(emptyList(), listOf(2L), listOf(2L), listOf(2L), listOf(4L))
        scan.written.assert().hasSize(3)
        scan.pauses.assert().containsExactly(100L, 200L)
    }

    @Test
    fun `a page whose search ended incomplete is read again from where it was, none of it written (#10646)`(): Unit =
        runBlocking {
            listOf(
                incomplete(3, pitId = "pit-moved", timedOut = true),
                incomplete(3, pitId = "pit-moved", failed = 1),
            ).forEach { unfinished ->
                val scan = Scan(
                    searches = listOf(page(1, 2), unfinished, page(3, 4), page(5)),
                    bulks = listOf(written(1, 2), written(3, 4), written(5)),
                )

                scan.run().assert().isEqualTo(PagedRewriteResult(updated = 5))

                val cursors = scan.searched.map { search -> search.searchAfter().map { it.longValue() } }
                cursors.assert().containsExactly(emptyList(), listOf(2L), listOf(2L), listOf(4L))
                // The retry reads the point in time the incomplete answer named last.
                scan.searched.map { it.pit()?.id() }.assert()
                    .containsExactly("pit-1", "pit-next", "pit-moved", "pit-next")
                scan.writtenIds.assert().containsExactly(listOf("d1", "d2"), listOf("d3", "d4"), listOf("d5"))
                scan.pauses.assert().containsExactly(100L)
            }
        }

    @Test
    fun `a last refresh that fails for now is asked for again, without another scan`(): Unit = runBlocking {
        val scan = Scan(
            searches = threePages,
            bulks = listOf(written(1, 2), written(3, 4), written(5)),
            refreshes = listOf(refreshed(), refusedWith(503, "unavailable_shards_exception"), refreshed()),
        )

        scan.run().assert().isEqualTo(PagedRewriteResult(updated = 5))

        scan.verifyRefreshes(3)
        scan.searched.assert().hasSize(3)
        scan.pauses.assert().containsExactly(100L)
    }

    @Test
    fun `a rewrite another node took over while it paused before a retry stops there`(): Unit = runBlocking {
        suspend fun Scan.stopped(): PagedRewriteResult {
            var asked = 0
            // Asked before the page, and then before the first retry.
            return run(onPage = { ++asked == 1 }).also {
                asked.assert().isEqualTo(2)
                pauses.assert().containsExactly(100L)
            }
        }

        listOf(incomplete(1, timedOut = true), failed(IOException("connection reset"))).forEach { unread ->
            val reading = Scan(searches = listOf(unread), bulks = emptyList())
            reading.stopped().assert().isEqualTo(PagedRewriteResult(completed = false))
            reading.searched.assert().hasSize(1)
        }

        // Each document is a request of its own: the one after the failed one is not sent.
        val writing = Scan(
            searches = listOf(page(1, 2)),
            bulks = listOf(refusedWith(503, "cluster_block_exception")),
            maxBulkBytes = 1,
        )
        writing.stopped().assert().isEqualTo(PagedRewriteResult(completed = false))
        writing.writtenIds.assert().containsExactly(listOf("d1"))

        val refreshing = Scan(
            searches = listOf(page(1)),
            bulks = listOf(written(1)),
            refreshes = listOf(refreshed(), refusedWith(503, "unavailable_shards_exception")),
        )
        refreshing.stopped().assert().isEqualTo(PagedRewriteResult(updated = 1, completed = false))
        refreshing.verifyRefreshes(2)
    }

    @Test
    fun `a request that keeps failing fails the rewrite once its retries are used up`(): Unit = runBlocking {
        val attempts = ElasticsearchPagedRewrite.MAX_TRANSIENT_ATTEMPTS
        val backoff = listOf(100L, 200L, 400L, 800L, 1_600L, 3_200L, 6_400L, 10_000L, 10_000L)

        val rejected = Scan(
            searches = listOf(page(1)),
            bulks = listOf(answered(bulkOf(bulkItem("d1", 429, "es_rejected_execution_exception")))),
        )
        assertThrows<StorageBusyException> { rejected.run() }
            .message.assert().contains("429", "[d1]", INDEX, "es_rejected_execution_exception")
        rejected.written.assert().hasSize(attempts)
        rejected.pauses.assert().isEqualTo(backoff)

        val unwritten = Scan(listOf(page(1)), listOf(refusedWith(503, "cluster_block_exception")))
        assertThrows<StorageUnavailableException> { unwritten.run() }
        unwritten.written.assert().hasSize(attempts)

        val unread = Scan(listOf(failed(IOException("connection refused"))), emptyList())
        assertThrows<StorageUnavailableException> { unread.run() }
        unread.searched.assert().hasSize(attempts)
        unread.pauses.assert().isEqualTo(backoff)

        val unfinished = Scan(listOf(incomplete(1, failed = 1)), emptyList())
        assertThrows<StorageUnavailableException> { unfinished.run() }
            .message.assert().contains(INDEX, "timedOut=false", "failedShards=1")
        unfinished.searched.assert().hasSize(attempts)
        unfinished.pauses.assert().isEqualTo(backoff)
    }

    @Test
    fun `a failure no retry clears is thrown at once, even beside a document rejected for now`(): Unit = runBlocking {
        fun beside(other: BulkResponseItem) = Scan(
            searches = listOf(page(1, 2)),
            bulks = listOf(answered(bulkOf(bulkItem("d1", 429, "es_rejected_execution_exception"), other))),
        )

        val removed = beside(bulkItem("d2", 404, "index_not_found_exception"))
        ElasticsearchFailures.isIndexNotFound(assertThrows<ElasticsearchException> { removed.run() })
            .assert().isTrue()
        val broken = beside(bulkItem("d2", 500, "illegal_state_exception"))
        assertThrows<IllegalStateException> { broken.run() }
            .message.assert().contains("status 500", "illegal_state_exception")
        listOf(removed, broken).forEach {
            it.written.assert().hasSize(1)
            it.pauses.assert().isEmpty()
        }

        val unread = Scan(listOf(refusedWith(500, "illegal_state_exception")), emptyList())
        assertThrows<ElasticsearchException> { unread.run() }.status().assert().isEqualTo(500)
        unread.searched.assert().hasSize(1)
        unread.pauses.assert().isEmpty()

        val unrefreshed = Scan(listOf(page(1)), listOf(written(1)), listOf(refreshed(), failed(indexGone())))
        assertThrows<ElasticsearchException> { unrefreshed.run() }
        unrefreshed.verifyRefreshes(2)
        unrefreshed.pauses.assert().isEmpty()
    }

    private companion object {
        const val INDEX = "wow_snapshot__ctx__thing"
    }
}
