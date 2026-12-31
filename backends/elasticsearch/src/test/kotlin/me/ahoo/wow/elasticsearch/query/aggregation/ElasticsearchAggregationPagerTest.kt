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

package me.ahoo.wow.elasticsearch.query.aggregation

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate
import co.elastic.clients.elasticsearch._types.aggregations.CompositeBucket
import co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest
import co.elastic.clients.elasticsearch.core.ClosePointInTimeResponse
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.OpenPointInTimeResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.query.backend.GroupWindow
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture

/**
 * Verifies [ElasticsearchAggregationPager] root-group page sizing (#10646): each page after the first probe is capped
 * by the remaining caller limit, at the rows the buckets of the previous page held, and not by it when they held none;
 * and it grows by at most 2x from the previous page so a narrow first group followed by wide groups cannot blow up
 * `search.max_buckets`.
 */
internal class ElasticsearchAggregationPagerTest : ElasticsearchAggregationCompilerFixtures() {
    private fun rootElementPlan(): ElasticsearchAggregationPlan {
        val query = aggregationQuery {
            expand("orders")
            terms("customerId", "customer", scope = AggregationGroupScope.ROOT)
            terms("status", "status")
            count("total")
        }
        return compileValidated(query, schema)
    }

    private fun rootBucket(customer: String, statuses: List<String>): CompositeBucket {
        val innerBuckets = statuses.map { status ->
            StringTermsBucket.of { b -> b.key(FieldValue.of(status)).docCount(1L) }
        }
        val groupAgg = Aggregate.of { a ->
            a.sterms { t -> t.buckets { bs -> bs.array(innerBuckets) }.sumOtherDocCount(0) }
        }
        val filterAgg = Aggregate.of { a ->
            a.filter { f ->
                f.docCount(statuses.size.toLong()).aggregations(innerGroupAggregationName(0), groupAgg)
            }
        }
        val nestedAgg = Aggregate.of { a ->
            a.nested { n -> n.docCount(statuses.size.toLong()).aggregations(filterAggregationName(0), filterAgg) }
        }
        return CompositeBucket.of { b ->
            b.key(mapOf("customer" to FieldValue.of(customer)))
                .docCount(1L)
                .aggregations(nestedAggregationName(0), nestedAgg)
        }
    }

    private fun rootPageResponse(
        buckets: List<CompositeBucket>,
        afterCustomer: String?,
    ): SearchResponse<Map<*, *>> = SearchResponse.of { res ->
        res.took(1)
            .timedOut(false)
            .pitId("pit-1")
            .shards { it.total(1).successful(1).failed(0) }
            .hits { it.hits(emptyList()) }
            .aggregations(
                ROOT_AGGREGATION,
                Aggregate.of { a ->
                    a.composite { c ->
                        c.buckets { bs -> bs.array(buckets) }
                        if (afterCustomer != null) {
                            c.afterKey(mapOf("customer" to FieldValue.of(afterCustomer)))
                        }
                        c
                    }
                },
            )
    }

    private fun mockPagerClient(
        responses: List<SearchResponse<Map<*, *>>>,
        requestedSizes: MutableList<Int>,
    ): ElasticsearchAsyncClient {
        val queue = ArrayDeque(responses)
        return mockPagerClient(requestedSizes) { queue.removeFirst() }
    }

    /** A client that answers each search with what [respond] gives for the size of its outer composite. */
    private fun mockPagerClient(
        requestedSizes: MutableList<Int>,
        respond: (Int) -> SearchResponse<Map<*, *>>,
    ): ElasticsearchAsyncClient = mockk(relaxed = true) {
        every { openPointInTime(any<OpenPointInTimeRequest>()) } returns
            CompletableFuture.completedFuture(
                OpenPointInTimeResponse.of {
                    it.id("pit-1").shards { s -> s.total(1).successful(1).failed(0) }
                },
            )
        every { closePointInTime(any<ClosePointInTimeRequest>()) } returns
            CompletableFuture.completedFuture(ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) })
        every { search(any<SearchRequest>(), Map::class.java) } answers {
            val request = firstArg<SearchRequest>()
            val size = checkNotNull(request.aggregations()[ROOT_AGGREGATION]?.composite()?.size())
            requestedSizes += size
            CompletableFuture.completedFuture(respond(size))
        }
    }

    /**
     * Pages customers as a composite does: each search gets as many of the next ones as it asks for, and none after the
     * last. Customer `c<n>` holds one row where [kept] says so at `n`; elsewhere the element filters leave it empty.
     */
    private fun customerPages(kept: List<Boolean>): (Int) -> SearchResponse<Map<*, *>> {
        var next = 0
        return { size ->
            val page = next until minOf(next + size, kept.size)
            next += page.count()
            rootPageResponse(
                page.map { rootBucket("c$it", if (kept[it]) listOf("s1") else emptyList()) },
                afterCustomer = page.lastOrNull()?.let { "c$it" },
            )
        }
    }

    @Test
    fun `root group pages double at most 2x after a narrow first group and respect widest seen`(): Unit = runBlocking {
        val plan = rootElementPlan()
        // Page 1: narrow customer with 1 status -> size 1.
        // Page 2: grows at most 2x to size 2 (never 100); returns 2 wide customers of 10 statuses each (widest = 10).
        // Page 3: capacity (100) / widest (10) = 10, but grows at most 2x from 2 -> size 4.
        // Page 4: exhausted.
        val wide = (1..10).map { "s$it" }
        val responses = listOf(
            rootPageResponse(listOf(rootBucket("c1", listOf("s1"))), afterCustomer = "c1"),
            rootPageResponse(listOf(rootBucket("c2", wide), rootBucket("c3", wide)), afterCustomer = "c3"),
            rootPageResponse(listOf(rootBucket("c4", wide)), afterCustomer = "c4"),
            rootPageResponse(emptyList(), afterCustomer = null),
        )
        val sizes = mutableListOf<Int>()
        val pager = ElasticsearchAggregationPager(mockPagerClient(responses, sizes), "test", batchSize = 100)

        val rows = pager.execute(plan, GroupWindow.All, timeout = null).toList()

        rows.size.assert().isEqualTo(31)
        sizes.assert().containsExactly(1, 2, 4, 8)
    }

    @Test
    fun `root group pages cap size by remaining caller limit`(): Unit = runBlocking {
        val plan = rootElementPlan()
        // Limit is 4:
        // Page 1: probe size = 1, returns 1 row -> remaining = 3.
        // Page 2: min(2x prev = 2, remaining = 3) = 2, returns 2 rows -> remaining = 1.
        // Page 3: min(2x prev = 4, remaining = 1) = 1, returns 1 row -> reaches limit 4.
        val responses = listOf(
            rootPageResponse(listOf(rootBucket("c1", listOf("s1"))), afterCustomer = "c1"),
            rootPageResponse(listOf("c2", "c3").map { rootBucket(it, listOf("s1")) }, afterCustomer = "c3"),
            rootPageResponse(listOf(rootBucket("c4", listOf("s1"))), afterCustomer = "c4"),
        )
        val sizes = mutableListOf<Int>()
        val pager = ElasticsearchAggregationPager(mockPagerClient(responses, sizes), "test", batchSize = 100)

        val rows = pager.execute(plan, GroupWindow.First(4), timeout = null).toList()

        rows.size.assert().isEqualTo(4)
        sizes.assert().containsExactly(1, 2, 1)
    }

    @Test
    fun `root groups the element filters leave empty should not hold the pages down to the rows still missing`(): Unit =
        runBlocking {
            // Limit is 3, and most customers keep no order:
            // Page 1: probe size = 1, no row -> nothing tells the yield.
            // Page 2: 2x prev = 2, 1 row of its 2 customers -> remaining = 2, which should take 4 customers.
            // Page 3: min(2x prev = 4, 4) = 4, 1 row of its 4 customers -> remaining = 1, which should take 4.
            // Page 4: min(2x prev = 8, 4) = 4, reaches limit 3; its second row is one too many.
            val kept = listOf("s1")
            val responses = listOf(
                rootPageResponse(listOf(rootBucket("c1", emptyList())), afterCustomer = "c1"),
                rootPageResponse(listOf(rootBucket("c2", emptyList()), rootBucket("c3", kept)), afterCustomer = "c3"),
                rootPageResponse(
                    listOf("c4", "c5", "c6").map { rootBucket(it, emptyList()) } + rootBucket("c7", kept),
                    afterCustomer = "c7",
                ),
                rootPageResponse(
                    listOf("c8", "c9").map { rootBucket(it, emptyList()) } + rootBucket("d1", kept) +
                        rootBucket("d2", kept),
                    afterCustomer = "d2",
                ),
            )
            val sizes = mutableListOf<Int>()
            val pager = ElasticsearchAggregationPager(mockPagerClient(responses, sizes), "test", batchSize = 100)

            val rows = pager.execute(rootElementPlan(), GroupWindow.First(3), timeout = null).toList()

            rows.map { it.path("customer").asString() }.assert().containsExactly("c3", "c7", "d1")
            sizes.assert().containsExactly(1, 2, 4, 4)
        }

    @Test
    fun `a long run of empty root groups after dense ones should double the pages, not stall them`(): Unit =
        runBlocking {
            // 999 customers of one row, then 10,000 the element filters leave empty, for a limit of 1000:
            // Pages 1 to 9: 1, 2, 4, ... 256, 511 rows -> remaining = 489.
            // Page 10: min(2x prev = 512, 489) = 489, 488 rows and the first empty customer -> remaining = 1, which
            // should take 2 at that page's yield.
            // Page 11: 2, no row -> nothing tells the yield, so each page after it doubles, up to the capacity.
            val sizes = mutableListOf<Int>()
            val client = mockPagerClient(sizes, customerPages(List(999) { true } + List(10_000) { false }))
            val pager = ElasticsearchAggregationPager(client, "test", batchSize = 10_000)

            val rows = pager.execute(rootElementPlan(), GroupWindow.First(1000), timeout = null).toList()

            rows.size.assert().isEqualTo(999)
            sizes.size.assert().isLessThanOrEqualTo(25)
            sizes.take(10).assert().containsExactly(1, 2, 4, 8, 16, 32, 64, 128, 256, 489)
            sizes.drop(10).assert()
                .containsExactly(2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 10_000)
        }

    @Test
    fun `sparse root groups after dense ones should be paged at their own yield`(): Unit = runBlocking {
        // 990 customers of one row, then one row in every 500 customers, for a limit of 1000: the last 10 rows take
        // 5000 customers, which a yield that still counted the dense ones would page little more than 10 at a time.
        val sizes = mutableListOf<Int>()
        val client = mockPagerClient(sizes, customerPages(List(990) { true } + List(10_000) { it % 500 == 499 }))
        val pager = ElasticsearchAggregationPager(client, "test", batchSize = 10_000)

        val rows = pager.execute(rootElementPlan(), GroupWindow.First(1000), timeout = null).toList()

        rows.size.assert().isEqualTo(1000)
        // The tenth sparse row: customer 990 + 4999.
        rows.last().path("customer").asString().assert().isEqualTo("c5989")
        sizes.size.assert().isLessThanOrEqualTo(25)
    }

    @Test
    fun `a limit of one root row should end with the probe that holds it`(): Unit = runBlocking {
        val responses = listOf(rootPageResponse(listOf(rootBucket("c1", listOf("s1", "s2"))), afterCustomer = "c1"))
        val sizes = mutableListOf<Int>()
        val pager = ElasticsearchAggregationPager(mockPagerClient(responses, sizes), "test", batchSize = 100)

        val rows = pager.execute(rootElementPlan(), GroupWindow.First(1), timeout = null).toList()

        rows.map { it.path("status").asString() }.assert().containsExactly("s1")
        sizes.assert().containsExactly(1)
    }

    @Test
    fun `a root page should fit the widest group, at most double, and never ask for none`() {
        rootPageSize(previousSize = 0, widest = 0, capacity = 100, wanted = 50).assert().isEqualTo(1)
        // No group seen yet has an element: any number of them may fit.
        rootPageSize(previousSize = 1, widest = 0, capacity = 100, wanted = null).assert().isEqualTo(2)
        rootPageSize(previousSize = 8, widest = 10, capacity = 100, wanted = null).assert().isEqualTo(10)
        // One group fills the page, or more than it.
        rootPageSize(previousSize = 8, widest = 100, capacity = 100, wanted = null).assert().isEqualTo(1)
        rootPageSize(previousSize = 8, widest = 101, capacity = 100, wanted = null).assert().isEqualTo(1)
        rootPageSize(previousSize = 64, widest = 1, capacity = 100, wanted = null).assert().isEqualTo(100)
        rootPageSize(previousSize = Int.MAX_VALUE - 1, widest = 1, capacity = Int.MAX_VALUE, wanted = null)
            .assert().isEqualTo(Int.MAX_VALUE)
        rootPageSize(previousSize = 8, widest = 1, capacity = 100, wanted = 3).assert().isEqualTo(3)
        rootPageSize(previousSize = 1, widest = 1, capacity = 1, wanted = null).assert().isEqualTo(1)
    }

    @Test
    fun `the root groups wanted should be those the missing rows take at the yield of the last page`() {
        wantedRootBuckets(limit = null, fetched = 5, lastBuckets = 5, lastRows = 5).assert().isNull()
        // Before the first page, and after a page without a row, however many rows came before it.
        wantedRootBuckets(limit = 10, fetched = 0, lastBuckets = 0, lastRows = 0).assert().isNull()
        wantedRootBuckets(limit = 1000, fetched = 999, lastBuckets = 1, lastRows = 0).assert().isNull()
        wantedRootBuckets(limit = 10, fetched = 4, lastBuckets = 2, lastRows = 2).assert().isEqualTo(6)
        // Groups of several rows each: the next ones may hold one each.
        wantedRootBuckets(limit = 10, fetched = 4, lastBuckets = 1, lastRows = 4).assert().isEqualTo(6)
        wantedRootBuckets(limit = 10, fetched = 2, lastBuckets = 7, lastRows = 2).assert().isEqualTo(28)
        wantedRootBuckets(limit = 3, fetched = 2, lastBuckets = 7, lastRows = 2).assert().isEqualTo(4)
        wantedRootBuckets(limit = 1000, fetched = 991, lastBuckets = 352, lastRows = 1).assert().isEqualTo(3168)
        wantedRootBuckets(limit = Int.MAX_VALUE, fetched = 1, lastBuckets = Int.MAX_VALUE, lastRows = 1)
            .assert().isEqualTo(Int.MAX_VALUE)
    }
}
