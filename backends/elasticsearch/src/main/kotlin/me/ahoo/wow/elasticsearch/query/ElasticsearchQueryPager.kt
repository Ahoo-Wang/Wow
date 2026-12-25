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
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.ResponseBody
import co.elastic.clients.elasticsearch.core.search.SourceFilter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.query.error.checkExecution
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.math.max
import kotlin.math.min

internal const val DEFAULT_SEARCH_BATCH_SIZE = 10_000
internal val DEFAULT_PIT_KEEP_ALIVE: Duration = Duration.ofMinutes(1)

/**
 * Streams the hits of a search past one page: the pages of [searchPages] over a point in time, until [search]'s limit
 * or the last hit.
 */
internal class ElasticsearchQueryPager(
    private val client: ElasticsearchAsyncClient,
    indexName: String,
    private val batchSize: Int = DEFAULT_SEARCH_BATCH_SIZE,
    keepAlive: Duration = DEFAULT_PIT_KEEP_ALIVE,
) {
    private val pointInTime = ElasticsearchPointInTime(client, indexName, keepAlive)

    init {
        require(batchSize in 1..DEFAULT_SEARCH_BATCH_SIZE) {
            "batchSize must be between 1 and $DEFAULT_SEARCH_BATCH_SIZE."
        }
        require(keepAlive.toMillis() > 0) { "keepAlive must be greater than or equal to 1ms." }
    }

    fun search(
        limit: Int?,
        query: Query,
        sourceFilter: SourceFilter?,
        sort: List<SortOptions>,
        timeout: Duration?,
        pageSize: Int = batchSize,
    ): Flow<Hit<ObjectNode>> {
        require(limit == null || limit >= 1) { "limit must be at least 1." }
        require(sort.isNotEmpty()) { "sort must not be empty when using search_after." }
        return pointInTime.use(timeout) { pit ->
            val hits = searchPages(limit, pageSize) { size, searchAfter ->
                val request = SearchRequest.of {
                    it.query(query)
                        .size(size)
                        .allowPartialSearchResults(false)
                        .trackTotalHits { trackHits -> trackHits.enabled(false) }
                        .pit { pitBuilder ->
                            pitBuilder.id(
                                pit.id
                            ).keepAlive { time -> time.time(pointInTime.keepAliveValue) }
                        }
                        .sort(sort)
                        .withTimeout(timeout)
                    if (searchAfter.isNotEmpty()) it.searchAfter(searchAfter)
                    if (sourceFilter != null) it.source { source -> source.filter(sourceFilter) }
                    it
                }
                val response = client.search(request, ObjectNode::class.java).awaitElasticsearchQuery(timeout)
                pit.update(response.pitId())
                response.requireComplete(timeout)
            }
            emitAll(hits)
        }
    }
}

/**
 * The hits of one [search] after another, until [limit] or the last hit: each is asked for at most [pageSize] hits after
 * the last one's sort values (`search_after`), the first after [searchAfter]. One whose answer does not fit in memory is
 * asked again for a tenth of its hits ([smallerPage]), and those after it for no more.
 */
internal fun searchPages(
    limit: Int?,
    pageSize: Int,
    searchAfter: List<FieldValue> = emptyList(),
    search: suspend (size: Int, searchAfter: List<FieldValue>) -> ResponseBody<ObjectNode>,
): Flow<Hit<ObjectNode>> = flow {
    var maxPageSize = pageSize
    var after = searchAfter
    var fetched = 0L
    while (true) {
        val size = if (limit == null) maxPageSize else min(maxPageSize.toLong(), limit - fetched).toInt()
        val response = orTooMuch(size) { search(size, after) }
        if (response == null) {
            maxPageSize = smallerPage(size)
            continue
        }
        val hits = response.hits().hits()
        hits.forEach { emit(it) }
        fetched += hits.size
        val hasNextPage = hits.size == size && (limit == null || fetched < limit.toLong())
        if (!hasNextPage) break
        after = hits.last().sort().also {
            checkExecution(it.isNotEmpty()) { "Elasticsearch search_after cursor must not be empty." }
        }
    }
}

/**
 * The answer of [search] for [size] hits, or null when it does not fit in memory ([ElasticsearchFailures.isTooMuchAtOnce])
 * and fewer hits can be asked for. The failure of a single hit is thrown, as any other.
 */
internal inline fun <T : Any> orTooMuch(size: Int, search: () -> T): T? = try {
    search()
} catch (
    @Suppress("TooGenericExceptionCaught") // The client's refusal and the cluster's share no closer type.
    failure: Exception,
) {
    if (size > 1 && ElasticsearchFailures.isTooMuchAtOnce(failure)) null else throw failure
}

/** How many hits to ask for after [size] were too many. */
internal fun smallerPage(size: Int): Int = max(1, size / SMALLER_BY)

private const val SMALLER_BY = 10
