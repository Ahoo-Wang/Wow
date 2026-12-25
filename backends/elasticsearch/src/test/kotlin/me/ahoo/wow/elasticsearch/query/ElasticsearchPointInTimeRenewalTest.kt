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
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate
import co.elastic.clients.elasticsearch._types.aggregations.CompositeAggregationSource
import co.elastic.clients.elasticsearch._types.aggregations.CompositeBucket
import co.elastic.clients.elasticsearch._types.query_dsl.Query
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
import co.elastic.clients.util.NamedValue
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPager
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPlan
import me.ahoo.wow.elasticsearch.query.aggregation.ROOT_AGGREGATION
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [ElasticsearchPointInTime] background renewal directly and through [ElasticsearchQueryPager],
 * [ElasticsearchAggregationPager], and [ElasticsearchPagedRewrite] (#10758).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ElasticsearchPointInTimeRenewalTest {
    private val sortById = listOf(SortOptions.of { s -> s.field { it.field("id").order(SortOrder.Asc) } })
    private val matchAll = Query.of { q -> q.matchAll { it } }

    @Test
    fun `slow session renews PIT every quarter keep-alive and stops renewing after close`() = runTest {
        val fake = FakePitServer(testScheduler, keepAliveMillis = 60_000L)
        val pit = ElasticsearchPointInTime(
            fake.client,
            "index",
            DEFAULT_PIT_KEEP_ALIVE,
            renewals = StandardTestDispatcher(testScheduler),
        )
        pit.withSession { session ->
            repeat(3) {
                delay(65_000L)
                fake.assertAlive()
                session.id.assert().isEqualTo("pit-1")
            }
        }
        fake.closedIds.assert().containsExactly("pit-1")
        val renewalsAtEnd = fake.renewalRequests.size
        renewalsAtEnd.assert().isGreaterThanOrEqualTo(12)
        fake.renewalRequests.forEach { request ->
            request.size().assert().isEqualTo(0)
            request.allowPartialSearchResults().assert().isTrue()
            request.trackTotalHits()?.enabled().assert().isFalse()
            request.query()?.isMatchAll.assert().isTrue()
            request.pit()?.keepAlive()?.time().assert().isEqualTo("1m")
        }
        // Advancing virtual time after close must send no further renewal.
        delay(120_000L)
        fake.renewalRequests.size.assert().isEqualTo(renewalsAtEnd)
    }

    @Test
    fun `fast session finishing before the first renewal interval sends zero renewals`() = runTest {
        val fake = FakePitServer(testScheduler, keepAliveMillis = 60_000L)
        val pit = ElasticsearchPointInTime(
            fake.client,
            "index",
            DEFAULT_PIT_KEEP_ALIVE,
            renewals = StandardTestDispatcher(testScheduler),
        )
        pit.withSession { delay(5_000L) }
        fake.renewalRequests.assert().isEmpty()
        fake.closedIds.assert().containsExactly("pit-1")
    }

    @Test
    fun `renewal updates pitId when unchanged, ignores blank ids, and never overwrites a newer page pitId`() = runTest {
        val renewalFuture = CompletableFuture<SearchResponse<Void>>()
        val fake = FakePitServer(testScheduler, keepAliveMillis = 4_000L)
        val attempt = AtomicInteger(0)
        every { fake.client.search(any<SearchRequest>(), Void::class.java) } answers {
            fake.renewalRequests += firstArg<SearchRequest>()
            when (attempt.incrementAndGet()) {
                1 -> CompletableFuture.completedFuture(emptyVoidResponse("pit-2"))
                2 -> CompletableFuture.completedFuture(emptyVoidResponse(" "))
                else -> renewalFuture
            }
        }
        val pit = ElasticsearchPointInTime(
            fake.client,
            "index",
            Duration.ofSeconds(4),
            renewals = StandardTestDispatcher(testScheduler),
        )
        pit.withSession { session ->
            // Attempt 1 rotates pit-1 -> pit-2 with no page search in between.
            delay(1_001L)
            session.id.assert().isEqualTo("pit-2")
            // Null/blank updates leave the session id unchanged.
            session.update(null)
            session.update(" ")
            session.renewed("pit-2", null)
            // Attempt 2 returns a blank pitId; attempt 3 sends pit-2 and stays in flight.
            delay(2_000L)
            fake.renewalRequests.size.assert().isEqualTo(3)
            session.id.assert().isEqualTo("pit-2")
            session.update("pit-3")
            renewalFuture.complete(emptyVoidResponse("pit-stale"))
            delay(100L)
            session.id.assert().isEqualTo("pit-3")
        }
        fake.closedIds.assert().containsExactly("pit-3")
    }

    @Test
    fun `mid-stream cancellation, consumer exception, and closing during a hanging renewal close PIT promptly`() =
        runTest {
            listOf(true, false).forEach { cancelByTake ->
                val fake = FakePitServer(testScheduler, keepAliveMillis = 4_000L)
                val pit = ElasticsearchPointInTime(
                    fake.client,
                    "index",
                    Duration.ofSeconds(4),
                    renewals = StandardTestDispatcher(testScheduler),
                )
                val flow = pit.use(timeout = null) {
                    emit(1)
                    emit(2)
                }
                if (cancelByTake) {
                    flow.take(1).collect { delay(1_500L) }
                } else {
                    assertThrows<IllegalStateException> {
                        flow.collect {
                            delay(1_500L)
                            error("consumer failed")
                        }
                    }
                }
                val atEnd = fake.renewalRequests.size
                atEnd.assert().describedAs("cancelByTake=$cancelByTake").isGreaterThanOrEqualTo(1)
                fake.closedIds.assert().describedAs("cancelByTake=$cancelByTake").containsExactly("pit-1")
                delay(10_000L)
                fake.renewalRequests.size.assert().describedAs("cancelByTake=$cancelByTake").isEqualTo(atEnd)
            }

            // Ending a session while a renewal future hangs closes the PIT immediately without waiting on the future.
            val hanging = CompletableFuture<SearchResponse<Void>>()
            val fake = FakePitServer(testScheduler, keepAliveMillis = 4_000L)
            every { fake.client.search(any<SearchRequest>(), Void::class.java) } answers {
                fake.renewalRequests += firstArg<SearchRequest>()
                hanging
            }
            val pit = ElasticsearchPointInTime(
                fake.client,
                "index",
                Duration.ofSeconds(4),
                renewals = StandardTestDispatcher(testScheduler),
            )
            pit.withSession {
                delay(1_100L)
                fake.renewalRequests.size.assert().isEqualTo(1)
            }
            fake.closedIds.assert().containsExactly("pit-1")
        }

    @Test
    fun `transient 503, hanging renewal, partial shard failure, and future CancellationException keep renewing`() =
        runTest {
            val fake = FakePitServer(testScheduler, keepAliveMillis = 6_000L)
            val attempt = AtomicInteger(0)
            every { fake.client.search(any<SearchRequest>(), Void::class.java) } answers {
                val request = firstArg<SearchRequest>()
                fake.renewalRequests += request
                when (attempt.incrementAndGet()) {
                    1 -> CompletableFuture.failedFuture(esError(503, "unavailable_shards_exception"))
                    2 -> fake.handleRenewal(request, record = false)
                    3 -> CompletableFuture() // hangs past withTimeoutOrNull(1.5s)
                    4 -> CompletableFuture.failedFuture(CancellationException("transport cancelled"))
                    5 -> fake.handleRenewal(request, record = false, failedShards = 1)
                    else -> fake.handleRenewal(request, record = false)
                }
            }
            val pit = ElasticsearchPointInTime(
                fake.client,
                "index",
                Duration.ofSeconds(6),
                renewals = StandardTestDispatcher(testScheduler),
            )
            pit.withSession {
                delay(11_000L)
                fake.assertAlive()
            }
            attempt.get().assert().isGreaterThanOrEqualTo(6)
            fake.closedIds.assert().containsExactly("pit-1")
        }

    @Test
    fun `permanent renewal 404 still finishes the current page without failing the session`() = runTest {
        val fake = FakePitServer(testScheduler, keepAliveMillis = 4_000L)
        every { fake.client.search(any<SearchRequest>(), Void::class.java) } returns
            CompletableFuture.failedFuture(esError(404, "search_context_missing_exception"))
        val pit = ElasticsearchPointInTime(
            fake.client,
            "index",
            Duration.ofSeconds(4),
            renewals = StandardTestDispatcher(testScheduler),
        )
        val result = pit.withSession {
            delay(5_000L)
            "done"
        }
        result.assert().isEqualTo("done")
        fake.closedIds.assert().containsExactly("pit-1")
    }

    @Test
    fun `non-fatal LinkageError keeps session alive while fatal OutOfMemoryError fails the session`() = runTest {
        val nonFatal = FakePitServer(testScheduler, keepAliveMillis = 4_000L)
        val attempt = AtomicInteger(0)
        every { nonFatal.client.search(any<SearchRequest>(), Void::class.java) } answers {
            val request = firstArg<SearchRequest>()
            when (attempt.incrementAndGet()) {
                1 -> throw LinkageError("non-fatal linkage error")
                2 -> throw StackOverflowError("non-fatal stack overflow")
                else -> nonFatal.handleRenewal(request)
            }
        }
        val alivePit = ElasticsearchPointInTime(
            nonFatal.client,
            "index",
            Duration.ofSeconds(4),
            renewals = StandardTestDispatcher(testScheduler),
        )
        alivePit.withSession {
            delay(5_000L)
            nonFatal.assertAlive()
        }
        attempt.get().assert().isGreaterThanOrEqualTo(4)

        val fatal = FakePitServer(testScheduler, keepAliveMillis = 4_000L)
        every { fatal.client.search(any<SearchRequest>(), Void::class.java) } answers {
            throw OutOfMemoryError("fatal oom")
        }
        val fatalPit = ElasticsearchPointInTime(
            fatal.client,
            "index",
            Duration.ofSeconds(4),
            renewals = StandardTestDispatcher(testScheduler),
        )
        assertThrows<OutOfMemoryError> {
            fatalPit.withSession { delay(5_000L) }
        }
        fatal.closedIds.assert().containsExactly("pit-1")
    }

    @Test
    fun `blocking consumer and a stalled renewal on another session do not starve PIT renewal or close`(): Unit =
        runBlocking {
            val blockedEntered = CountDownLatch(1)
            val releaseBlocked = CountDownLatch(1)
            val secondRenewed = CountDownLatch(1)

            val stalledClient = basePitClient("pit-blocked") {
                blockedEntered.countDown()
                releaseBlocked.await(5, TimeUnit.SECONDS)
                CompletableFuture.completedFuture(emptyVoidResponse("pit-blocked"))
            }
            val fastClient = basePitClient("pit-fast") {
                secondRenewed.countDown()
                CompletableFuture.completedFuture(emptyVoidResponse("pit-fast"))
            }

            val stalledSession = async(Dispatchers.Default) {
                ElasticsearchPointInTime(stalledClient, "index", Duration.ofMillis(40)).withSession {
                    blockedEntered.await(5, TimeUnit.SECONDS).assert().isTrue()
                    releaseBlocked.await(5, TimeUnit.SECONDS)
                }
            }
            try {
                blockedEntered.await(5, TimeUnit.SECONDS).assert().isTrue()
                // Block the sole runBlocking thread while session 1's renewal thread is also blocked:
                // VirtualThreads.dispatcher must still renew and close session 2 promptly.
                ElasticsearchPointInTime(fastClient, "index", Duration.ofMillis(40)).withSession {
                    secondRenewed.await(5, TimeUnit.SECONDS).assert().isTrue()
                }
            } finally {
                releaseBlocked.countDown()
                stalledSession.await()
            }
        }

    @Test
    fun `query pager renews PIT while consumer pauses`(): Unit = runBlocking {
        val renewals = CountDownLatch(2)
        val client = basePitClient("pit-q") {
            renewals.countDown()
            CompletableFuture.completedFuture(emptyVoidResponse("pit-q"))
        }
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<SearchRequest>()
            val from = req.searchAfter().firstOrNull()?.longValue()?.toInt()?.plus(1) ?: 0
            CompletableFuture.completedFuture(pageResponse((from until 4).take(checkNotNull(req.size())), "pit-q"))
        }
        val ids = mutableListOf<Int>()
        ElasticsearchQueryPager(client, "index", batchSize = 2, keepAlive = Duration.ofMillis(80))
            .search(limit = null, query = matchAll, sourceFilter = null, sort = sortById, timeout = null)
            .collect { hit ->
                if (ids.isEmpty()) renewals.await(5, TimeUnit.SECONDS).assert().isTrue()
                ids += hit.source()!!.path("n").intValue()
            }
        ids.assert().containsExactly(0, 1, 2, 3)
    }

    @Test
    fun `aggregation pager renews PIT while consumer pauses`(): Unit = runBlocking {
        val renewals = CountDownLatch(2)
        val pages = AtomicInteger(0)
        val client = basePitClient("pit-a") {
            renewals.countDown()
            CompletableFuture.completedFuture(emptyVoidResponse("pit-a"))
        }
        every { client.search(any<SearchRequest>(), Map::class.java) } answers {
            val page = pages.incrementAndGet()
            val buckets =
                if (page == 1) listOf(compositeBucket("g1"), compositeBucket("g2")) else listOf(compositeBucket("g3"))
            val after = if (page == 1) mapOf("city" to FieldValue.of("g2")) else emptyMap()
            CompletableFuture.completedFuture(compositeResponse(buckets, after))
        }
        val plan = ElasticsearchAggregationPlan(
            rootQuery = matchAll,
            elements = emptyList(),
            groupSources = listOf(
                NamedValue.of("city", CompositeAggregationSource.of { s -> s.terms { it.field("city") } }),
            ),
            metrics = emptyList(),
            runtimeMappings = emptyMap(),
            effectiveSort = emptyList(),
        )
        val groups = mutableListOf<String>()
        ElasticsearchAggregationPager(client, "index", batchSize = 2, keepAlive = Duration.ofMillis(80))
            .execute(plan, GroupWindow.All, timeout = null)
            .collect { row ->
                if (groups.isEmpty()) renewals.await(5, TimeUnit.SECONDS).assert().isTrue()
                groups += row.path("city").stringValue()
            }
        groups.assert().containsExactly("g1", "g2", "g3")
    }

    @Test
    fun `paged rewrite renews PIT while throttled between pages`(): Unit = runBlocking {
        val renewals = CountDownLatch(2)
        val client = basePitClient("pit-r") {
            renewals.countDown()
            CompletableFuture.completedFuture(emptyVoidResponse("pit-r"))
        }
        val indicesClient = mockk<ElasticsearchIndicesAsyncClient> {
            every {
                refresh(
                    any<
                        java.util.function.Function<
                            RefreshRequest.Builder,
                            co.elastic.clients.util.ObjectBuilder<RefreshRequest>,
                            >,
                        >(),
                )
            } returns CompletableFuture.completedFuture(
                RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } },
            )
        }
        every { client.indices() } returns indicesClient
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<SearchRequest>()
            val from = req.searchAfter().firstOrNull()?.longValue()?.toInt()?.plus(1) ?: 0
            CompletableFuture.completedFuture(pageResponse((from until 4).take(checkNotNull(req.size())), "pit-r"))
        }
        every { client.bulk(any<BulkRequest>()) } answers {
            val ops = firstArg<BulkRequest>().operations()
            CompletableFuture.completedFuture(
                BulkResponse.of { bulk ->
                    bulk.took(1).errors(false).items(
                        ops.map { op ->
                            BulkResponseItem.of { item ->
                                item.operationType(OperationType.Index)
                                    .index("index")
                                    .id(op.index<ObjectNode>()?.id())
                                    .status(200)
                            }
                        },
                    )
                },
            )
        }
        val rewrite = ElasticsearchPagedRewrite(
            client,
            rewriteRate = 1,
            pageSize = 2,
            keepAlive = Duration.ofMillis(80),
            pause = { renewals.await(5, TimeUnit.SECONDS).assert().isTrue() },
        ).rewrite("index")
        rewrite.completed.assert().isTrue()
        rewrite.updated.assert().isEqualTo(4L)
    }

    private fun basePitClient(
        pitId: String,
        onRenewal: (SearchRequest) -> CompletableFuture<SearchResponse<Void>>,
    ): ElasticsearchAsyncClient = mockk {
        every { openPointInTime(any<OpenPointInTimeRequest>()) } returns CompletableFuture.completedFuture(
            OpenPointInTimeResponse.of { it.id(pitId).shards { s -> s.total(1).successful(1).failed(0) } },
        )
        every { closePointInTime(any<ClosePointInTimeRequest>()) } returns CompletableFuture.completedFuture(
            ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) },
        )
        every { search(any<SearchRequest>(), Void::class.java) } answers { onRenewal(firstArg()) }
    }

    private inner class FakePitServer(
        private val scheduler: TestCoroutineScheduler,
        private val keepAliveMillis: Long,
    ) {
        var expiresAt: Long = 0L
        val renewalRequests = CopyOnWriteArrayList<SearchRequest>()
        val closedIds = CopyOnWriteArrayList<String>()

        val client: ElasticsearchAsyncClient = mockk {
            every { openPointInTime(any<OpenPointInTimeRequest>()) } answers {
                extend()
                CompletableFuture.completedFuture(
                    OpenPointInTimeResponse.of { it.id("pit-1").shards { s -> s.total(1).successful(1).failed(0) } },
                )
            }
            every { closePointInTime(any<ClosePointInTimeRequest>()) } answers {
                closedIds += firstArg<ClosePointInTimeRequest>().id()
                CompletableFuture.completedFuture(ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) })
            }
            every { search(any<SearchRequest>(), Void::class.java) } answers { handleRenewal(firstArg()) }
        }

        fun assertAlive() {
            if (scheduler.currentTime > expiresAt) throw esError(404, "search_context_missing_exception")
        }

        fun extend() {
            expiresAt = scheduler.currentTime + keepAliveMillis
        }

        fun handleRenewal(
            request: SearchRequest,
            record: Boolean = true,
            failedShards: Int = 0,
        ): CompletableFuture<SearchResponse<Void>> {
            if (record) renewalRequests += request
            return if (scheduler.currentTime > expiresAt) {
                CompletableFuture.failedFuture(esError(404, "search_context_missing_exception"))
            } else {
                extend()
                CompletableFuture.completedFuture(emptyVoidResponse("pit-1", failedShards = failedShards))
            }
        }
    }

    private fun pageResponse(hits: List<Int>, pitId: String): SearchResponse<ObjectNode> =
        SearchResponse.of { response ->
            response.took(0).timedOut(false).pitId(pitId)
                .shards { it.total(1).successful(1).failed(0) }
                .hits {
                    it.hits(
                        hits.map { n ->
                            val source = WowJson.mapper.createObjectNode().put("n", n)
                            Hit.of { hit ->
                                hit.index("index").id("d$n").source(source)
                                    .sort { sort -> sort.longValue(n.toLong()) }
                            }
                        },
                    )
                }
        }

    private fun emptyVoidResponse(pitId: String, failedShards: Int = 0): SearchResponse<Void> =
        SearchResponse.of { response ->
            response.took(0).timedOut(false).pitId(pitId)
                .shards { it.total(1).successful(1 - failedShards).failed(failedShards) }
                .hits { it.hits(emptyList()) }
        }

    private fun compositeBucket(key: String): CompositeBucket = CompositeBucket.of { bucket ->
        bucket.key(mapOf("city" to FieldValue.of(key))).docCount(1L)
    }

    private fun compositeResponse(
        buckets: List<CompositeBucket>,
        afterKey: Map<String, FieldValue>,
    ): SearchResponse<Map<*, *>> = SearchResponse.of { response ->
        response.took(0).timedOut(false).pitId("pit-1")
            .shards { it.total(1).successful(1).failed(0) }
            .hits { it.hits(emptyList()) }
            .aggregations(
                ROOT_AGGREGATION,
                Aggregate.of { agg ->
                    agg.composite { comp ->
                        comp.buckets { it.array(buckets) }
                        if (afterKey.isNotEmpty()) comp.afterKey(afterKey)
                        comp
                    }
                },
            )
    }

    private fun esError(status: Int, type: String): ElasticsearchException = ElasticsearchException(
        "es/search",
        ErrorResponse.of { response ->
            response.status(status).error { error ->
                error.type("search_phase_execution_exception").reason("failed")
                    .rootCause { it.type(type).reason("No search context found") }
            }
        },
    )
}
