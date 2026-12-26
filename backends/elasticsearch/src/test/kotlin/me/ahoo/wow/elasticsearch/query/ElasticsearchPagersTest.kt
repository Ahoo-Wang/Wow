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
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest
import co.elastic.clients.elasticsearch.core.ClosePointInTimeResponse
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.OpenPointInTimeResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPager
import me.ahoo.wow.elasticsearch.query.aggregation.epochFactors
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.json.WowJson
import org.apache.hc.core5.http.ContentTooLongException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** The pagers refuse a batch or a keep-alive no search can run with, and read an answer too large for memory in parts. */
class ElasticsearchPagersTest {
    private val client = mockk<ElasticsearchAsyncClient>()

    @Test
    fun `a batch is between one and the search window and a keep-alive at least a millisecond`() {
        assertThrownBy<IllegalArgumentException> { ElasticsearchQueryPager(client, "index", batchSize = 0) }
        assertThrownBy<IllegalArgumentException> {
            ElasticsearchQueryPager(client, "index", batchSize = DEFAULT_SEARCH_BATCH_SIZE + 1)
        }
        assertThrownBy<IllegalArgumentException> { ElasticsearchQueryPager(client, "index", keepAlive = Duration.ZERO) }
        assertThrownBy<IllegalArgumentException> { ElasticsearchAggregationPager(client, "index", batchSize = 0) }
        assertThrownBy<IllegalArgumentException> {
            ElasticsearchAggregationPager(client, "index", keepAlive = Duration.ZERO)
        }
    }

    /** An index of hits of [weights], and a client that answers no search for more than [fits] together. */
    private inner class Index(
        private val weights: List<Int>,
        private val fits: Int,
        private val refusal: () -> Exception,
    ) {
        val sizes = mutableListOf<Int?>()
        val client = mockk<ElasticsearchAsyncClient> {
            every { openPointInTime(any<OpenPointInTimeRequest>()) } returns CompletableFuture.completedFuture(
                OpenPointInTimeResponse.of { it.id("pit").shards { s -> s.total(1).successful(1).failed(0) } },
            )
            every { closePointInTime(any<ClosePointInTimeRequest>()) } returns CompletableFuture.completedFuture(
                ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) },
            )
            every { search(any<SearchRequest>(), ObjectNode::class.java) } answers {
                val request = firstArg<SearchRequest>()
                sizes += request.size()
                val from = request.searchAfter().firstOrNull()?.let { it.longValue().toInt() + 1 } ?: 0
                val hits = weights.indices.drop(from).take(checkNotNull(request.size()))
                if (hits.sumOf(weights::get) > fits) {
                    CompletableFuture.failedFuture(refusal())
                } else {
                    CompletableFuture.completedFuture(page(hits))
                }
            }
        }
        val type = AggregateType("shop", "cart")
        val backend = ElasticsearchQueryBackend(
            QueryModelRef.Snapshot(type),
            client,
            "index",
            documents,
            batchSize = 100
        )

        fun list(limit: Int?): List<Int> = runBlocking {
            backend.stream(QueryAdmission.Trusted.list(ListQuery(limit = limit), nativeSchema())).toList().numbers()
        }

        fun page(window: PageWindow) = runBlocking {
            val tenant = QueryField("tenantId")
            val query = ListQuery(sort = listOf(Sort(tenant, Sort.Direction.ASC)))
            val schema = nativeSchema(fields = mapOf(tenant to nativeBindings(tenant, QueryCapability.SORT)))
            backend.page(QueryAdmission.Trusted.list(query, schema), window)
        }
    }

    private val documents = object : ElasticsearchQueryDocuments {
        override val payload = "state"
        override fun record(source: ObjectNode): ObjectNode = source
    }

    private fun List<ObjectNode>.numbers() = map { it.path("n").intValue() }

    private fun page(hits: List<Int>): SearchResponse<ObjectNode> = SearchResponse.of { response ->
        response.took(0).timedOut(false)
            .shards { it.total(1).successful(1).failed(0) }
            .hits {
                it.hits(
                    hits.map { n ->
                        val source = WowJson.mapper.createObjectNode().put("n", n)
                        Hit.of { hit -> hit.index("index").source(source).sort { sort -> sort.longValue(n.toLong()) } }
                    },
                )
            }
    }

    /** The two refusals of an answer that does not fit in memory, as the client and Elasticsearch 9.5 give them. */
    private val refusals: List<() -> Exception> = listOf(
        { ContentTooLongException(TOO_LONG) },
        {
            ElasticsearchException(
                "es/search",
                ErrorResponse.of { response ->
                    response.status(429).error { error ->
                        error.type("search_phase_execution_exception").reason("all shards failed")
                            .rootCause { it.type("circuit_breaking_exception").reason("[request] Data too large") }
                    }
                },
            )
        },
    )

    @Test
    fun `a list whose answer does not fit in memory is asked for in tenths, and comes whole and in order`() {
        refusals.forEach { refusal ->
            // Each search is of the whole page until one does not fit; the rest keep the size that did.
            val late = Index(List(100) { 1 } + List(25) { 9 }, fits = 100, refusal)
            late.list(limit = null).assert().isEqualTo((0 until 125).toList())
            late.sizes.assert().containsExactly(100, 100, 10, 10, 10)

            val limited = Index(List(80) { 9 }, fits = 100, refusal)
            limited.list(limit = 60).assert().isEqualTo((0 until 60).toList())
            limited.sizes.assert().containsExactly(60, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6)

            val heavy = Index(List(3) { 60 }, fits = 100, refusal)
            heavy.list(limit = null).assert().isEqualTo((0 until 3).toList())
            heavy.sizes.assert().containsExactly(100, 10, 1, 1, 1, 1)
        }
        // One that fits is one search, whatever its limit.
        val small = Index(List(80) { 1 }, fits = 100, refusals.first())
        small.list(limit = 60).assert().hasSize(60)
        small.list(limit = null).assert().hasSize(80)
        small.sizes.assert().containsExactly(60, 100)
    }

    @Test
    fun `a cursor page is asked for in tenths too, each row with its position`() {
        refusals.forEach { refusal ->
            val index = Index(List(80) { 9 }, fits = 100, refusal)
            val after = CursorPosition(listOf(FieldValue.of(9L)))
            val page = index.page(PageWindow.Keyset(after, limit = 25))
            page.rows.numbers().assert().isEqualTo((10 until 35).toList())
            checkNotNull(page.positions).map { (it.values.single() as FieldValue).longValue() }
                .assert().isEqualTo((10L until 35L).toList())
            index.sizes.assert().containsExactly(25, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1)
        }
    }

    @Test
    fun `an answer that cannot be split fails naming the limit, and not as an outage`() {
        val index = Index(List(3) { 101 }, fits = 100, refusals.first())
        listOf(
            { index.list(limit = null) },
            { index.list(limit = 1) },
            { index.page(PageWindow.Keyset(after = null, limit = 1)) },
            // Its rows and its total are of one moment, so it is one search.
            { index.page(PageWindow.Offset(0, 3, withTotal = true)) },
        ).forEach { read ->
            val failure = assertThrows<QueryExecutionException> { read() }
            failure.errorCode.assert().isEqualTo(QueryErrors.FAILED)
            failure.message.assert().contains(TOO_LONG)
        }
        // The cluster's own refusal may be other requests' doing: a retry may pass.
        assertThrows<StorageBusyException> { Index(List(3) { 101 }, fits = 100, refusals.last()).list(limit = null) }
    }

    @Test
    fun `every epoch unit converts to milliseconds`() {
        java.util.concurrent.TimeUnit.entries.associateWith { it.epochFactors }.values.toSet().size.assert().isEqualTo(
            7
        )
        java.util.concurrent.TimeUnit.SECONDS.epochFactors.assert().isEqualTo(1_000L to 1L)
        java.util.concurrent.TimeUnit.NANOSECONDS.epochFactors.assert().isEqualTo(1L to 1_000_000L)
    }

    @Test
    fun `a keep-alive is written in minutes when it is whole minutes`() {
        ElasticsearchPointInTime(client, "index", Duration.ofMinutes(2)).keepAliveValue.assert().isEqualTo("2m")
        ElasticsearchPointInTime(client, "index", Duration.ofMillis(1500)).keepAliveValue.assert().isEqualTo("1500ms")
    }

    private companion object {
        const val TOO_LONG = "entity content is too long [104867393] for the configured buffer limit [104857600]"
    }
}
