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
 * by the remaining caller limit, at the rows the buckets seen so far held, and grows by at most 2x from the previous
 * page so a narrow first group followed by wide groups cannot blow up `search.max_buckets`.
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
        return mockk(relaxed = true) {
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
                requestedSizes += checkNotNull(request.aggregations()[ROOT_AGGREGATION]?.composite()?.size())
                CompletableFuture.completedFuture(queue.removeFirst())
            }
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
            // Page 2: 2x prev = 2, 1 row of 3 customers seen -> remaining = 2, which should take 6 customers.
            // Page 3: min(2x prev = 4, 6) = 4, 1 row -> 2 rows of 7 customers, remaining = 1, which should take 4.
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
    fun `the root groups wanted should be those the missing rows take at the yield seen`() {
        wantedRootBuckets(limit = null, seen = 5, fetched = 5).assert().isNull()
        wantedRootBuckets(limit = 10, seen = 5, fetched = 0).assert().isNull()
        wantedRootBuckets(limit = 10, seen = 4, fetched = 4).assert().isEqualTo(6)
        // Groups of several rows each: the next ones may hold one each.
        wantedRootBuckets(limit = 10, seen = 1, fetched = 4).assert().isEqualTo(6)
        wantedRootBuckets(limit = 10, seen = 7, fetched = 2).assert().isEqualTo(28)
        wantedRootBuckets(limit = 3, seen = 7, fetched = 2).assert().isEqualTo(4)
        wantedRootBuckets(limit = Int.MAX_VALUE, seen = Long.MAX_VALUE, fetched = 1).assert().isEqualTo(Int.MAX_VALUE)
    }
}
