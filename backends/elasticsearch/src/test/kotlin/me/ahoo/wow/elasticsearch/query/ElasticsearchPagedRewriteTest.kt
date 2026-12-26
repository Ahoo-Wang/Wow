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
 * documents and HTTP 409 conflicts while failing on transient errors, rate limiting, and stopping when superseded.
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
    ): ElasticsearchAsyncClient {
        val pageQueue = ArrayDeque(pages)
        val bulkQueue = ArrayDeque(bulks)
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
                CompletableFuture.completedFuture(
                    RefreshResponse.of {
                        it.shards { s -> s.total(1).successful(1 - refreshFailed).failed(refreshFailed) }
                    },
                )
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
    fun `throws on failed refresh, incomplete search, empty sort cursor, transient bulk failure, and invalid args`():
        Unit = runBlocking {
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
        assertThrows<IllegalStateException> {
            ElasticsearchPagedRewrite(mockClient(listOf(pageOf(emptyList(), timedOut = true)))).rewrite(INDEX)
        }
        assertThrows<IllegalStateException> {
            ElasticsearchPagedRewrite(mockClient(listOf(pageOf(emptyList(), failedShards = 1)))).rewrite(INDEX)
        }
        val noSortHit = Hit.of<ObjectNode> { it.index(INDEX).id("d1").source(nodes.objectNode()) }
        assertThrows<IllegalStateException> {
            ElasticsearchPagedRewrite(
                mockClient(listOf(pageOf(listOf(noSortHit))), listOf(bulkOf(bulkItem("d1", 200)))),
                pageSize = 1,
            ).rewrite(INDEX)
        }
        val transientClient = mockClient(
            listOf(pageOf(listOf(hitOf("d1", 1)))),
            listOf(bulkOf(bulkItem("d1", 429, "es_rejected_execution_exception", "queue full"))),
        )
        assertThrows<IllegalStateException> {
            ElasticsearchPagedRewrite(transientClient, pageSize = 2).rewrite(INDEX)
        }.message.assert().contains("status 429", "es_rejected_execution_exception")
        verify(exactly = 1) { transientClient.closePointInTime(any<ClosePointInTimeRequest>()) }

        // Sample formatting without overflow omits "; and N more".
        PagedRewriteResult(
            refusedCount = 1,
            refusedSamples = listOf(RefusedDocument("x", 400, "mapper")),
        ).describeRefused().assert().isEqualTo("document [x] (status 400, mapper)")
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

        val result = ElasticsearchPagedRewrite(client, rewriteRate = -1, pageSize = 200).rewrite(INDEX)
        result.completed.assert().isTrue()
        result.updated.assert().isEqualTo(5L)
        // 200 -> 20 (ContentTooLong) -> 2 (circuit breaker) -> scans 2, 2, 1 (does not stop early after 2 < 200!).
        requestedSizes.assert().containsExactly(200, 20, 2, 2, 2)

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
        capturedBulks.map { req -> req.operations().map { it.index<ObjectNode>().id() } }.assert().containsExactly(
            listOf("d1", "d2"),
            listOf("d3"),
            listOf("huge"),
            listOf("d5"),
        )
    }

    private companion object {
        const val INDEX = "wow_snapshot__ctx__thing"
    }
}
