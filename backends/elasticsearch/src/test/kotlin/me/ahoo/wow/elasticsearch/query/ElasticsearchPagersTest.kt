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
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest
import co.elastic.clients.elasticsearch.core.ClosePointInTimeResponse
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.OpenPointInTimeResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPager
import me.ahoo.wow.elasticsearch.query.aggregation.epochFactors
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.math.min

/** The pagers refuse a batch or a keep-alive no search can run with, and a list's pages fit the client's buffer. */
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

    @Test
    fun `a list asks for whole documents in smaller pages than for documents without their payload`() {
        val status = Projection(include = listOf(QueryField("state.status")))
        listOf(Projection(), status, Projection(exclude = listOf(QueryField("tenantId")))).forEach { whole ->
            sizes(whole, limit = null, stored = 1_200).assert().describedAs("$whole").containsExactly(500, 500, 500)
            sizes(whole, limit = 501, stored = 1_200).assert().describedAs("$whole").containsExactly(500, 1)
            sizes(whole, limit = 500, stored = 1_200).assert().describedAs("$whole").containsExactly(500)
        }
        listOf(
            Projection(include = listOf(QueryField("tenantId"))),
            Projection(exclude = listOf(QueryField("state"))),
        ).forEach { slim ->
            sizes(slim, limit = null, stored = 1_200).assert().describedAs("$slim").containsExactly(10_000)
            sizes(slim, limit = 10_000, stored = 1_200).assert().describedAs("$slim").containsExactly(10_000)
        }
    }

    /** The size of each search a list of [projection] and [limit] sends over [stored] matches, all of which it reads. */
    private fun sizes(projection: Projection, limit: Int?, stored: Int): List<Int?> = runBlocking {
        val requests = mutableListOf<SearchRequest>()
        val client = mockk<ElasticsearchAsyncClient> {
            every { openPointInTime(any<OpenPointInTimeRequest>()) } returns CompletableFuture.completedFuture(
                OpenPointInTimeResponse.of { it.id("pit").shards { s -> s.total(1).successful(1).failed(0) } },
            )
            every { closePointInTime(any<ClosePointInTimeRequest>()) } returns CompletableFuture.completedFuture(
                ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) },
            )
            every { search(any<SearchRequest>(), ObjectNode::class.java) } answers {
                val request = firstArg<SearchRequest>()
                val left = stored - requests.sumOf { checkNotNull(it.size()) }
                requests += request
                CompletableFuture.completedFuture(page(min(checkNotNull(request.size()), left)))
            }
        }
        val documents = object : ElasticsearchQueryDocuments {
            override val tieBreakers = listOf("aggregate_id")
            override val payload = "state"
            override fun record(source: ObjectNode): ObjectNode = source
        }
        val schema = nativeSchema(
            fields = listOf("tenantId", "state", "state.status").associate { path ->
                QueryField(path) to nativeBindings(QueryField(path))
            },
        )
        val query = QueryAdmission.Trusted.list(ListQuery(projection = projection, limit = limit), schema)
        ElasticsearchQueryBackend(AggregateType("shop", "cart"), client, "index", documents)
            .stream(query).count().assert().isEqualTo(min(limit ?: stored, stored))
        requests.map { it.size() }
    }

    private fun page(hits: Int): SearchResponse<ObjectNode> {
        val source = WowJson.mapper.createObjectNode()
        val hit = Hit.of<ObjectNode> { it.index("index").source(source).sort { sort -> sort.longValue(1) } }
        return SearchResponse.of { response ->
            response.took(0).timedOut(false)
                .shards { it.total(1).successful(1).failed(0) }
                .hits { it.hits(List(hits) { hit }) }
        }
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
}
