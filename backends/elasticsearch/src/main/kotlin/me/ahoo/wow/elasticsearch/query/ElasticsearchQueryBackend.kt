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
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.CountRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.TrackHits
import co.elastic.clients.util.ObjectBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationCompiler
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPager
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendFreshnessAware
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.checkExecution
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/**
 * How a query backend reads one kind of document of an index as the records of a query model: a snapshot
 * or an event stream.
 */
internal interface ElasticsearchQueryDocuments {
    /** The document field the domain's own values are stored in, the only one that may hold a decimal. */
    val payload: String

    /** The record of [source], without the store's own fields; a field a source filter left out is absent. */
    fun record(source: ObjectNode): ObjectNode
}

/**
 * A query backend of one aggregate type over its index: the four primitives compiled by the 9.x filter, sort,
 * projection and aggregation compilers on the bindings of
 * [ElasticsearchQuerySchemaAdapter][me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapter], each hit's
 * `_source` read as [documents] says.
 *
 * A list streams past one page over a point in time ([ElasticsearchQueryPager]); a bounded count or total
 * tracks `limit + 1` hits; a keyset page is a `search_after` window without a point in time. A list and a keyset page
 * whose answer does not fit in memory are read in smaller pages ([searchPages]); an offset page is one search, its rows
 * and its total of one moment, and fails. Lists and offset pages end their sort with the documents' tie-breakers, so
 * their order is total. Before the aggregate's first write its index does not exist yet: every read of a missing index
 * answers nothing (no rows, a count of `0`, no groups), as the snapshot store's own load does, rather than failing.
 */
internal class ElasticsearchQueryBackend(
    override val aggregateType: AggregateType,
    private val client: ElasticsearchAsyncClient,
    private val indexName: String,
    private val documents: ElasticsearchQueryDocuments,
    private val batchSize: Int = DEFAULT_SEARCH_BATCH_SIZE,
    keepAlive: Duration = DEFAULT_PIT_KEEP_ALIVE,
    /**
     * Called before each query, and not awaited: the index's mappings have a rewrite it owes looked at, apart from the
     * query ([ElasticsearchStateMappings.follow]). It neither suspends nor fails.
     */
    private val before: () -> Unit = {},
    /**
     * Current in-memory freshness signal for this index ([ElasticsearchStateMappings.freshness]):
     * [FreshnessSignal.REBUILDING] while a rewrite is owed or observed, [FreshnessSignal.HELD] after a paged rewrite
     * skipped refused documents, or `null` otherwise (#10373).
     */
    private val freshness: () -> FreshnessSignal? = { null },
    /**
     * Asked when a read finds the index missing, before it is answered as empty: it throws the refusal of an index
     * that was removed, and returns for one that does not exist yet.
     */
    private val missed: suspend () -> Unit = {},
) : QueryBackend, BackendFreshnessAware {
    private val queryPager = ElasticsearchQueryPager(client, indexName, batchSize, keepAlive)
    private val aggregationPager = ElasticsearchAggregationPager(client, indexName, batchSize, keepAlive)

    override val cursorPositions: CursorPositionCodec = ElasticsearchCursorCodec

    override fun freshnessSignal(): FreshnessSignal? = freshness()

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        val listQuery = query.query
        val onePage = listQuery.limit?.takeIf { it <= batchSize }
        val answer = onePage?.let { limit ->
            val request = searchRequest(query, listQuery, totalSort(query)) {
                it.from(0).size(limit).trackTotalHits { trackHits -> trackHits.enabled(false) }
            }
            orTooMuch(limit) { search(request, query.timeout) }
        }
        val hits = answer?.hits()?.hits()?.asFlow() ?: queryPager.search(
            limit = listQuery.limit,
            query = ElasticsearchFilterCompiler.compile(listQuery.filter, query),
            sourceFilter = ElasticsearchProjectionCompiler.compile(listQuery.projection, documents.payload, query),
            sort = totalSort(query) + SHARD_DOC_SORT,
            timeout = query.timeout,
            pageSize = onePage?.let(::smallerPage) ?: batchSize,
        )
        hits.collect { emit(it.record(query)) }
    }.orMissing(query)

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        orMissing(query, { emptyPage(window) }) {
            when (window) {
                is PageWindow.Offset -> offsetPage(query, window)
                is PageWindow.Keyset -> keysetPage(query, window)
            }
        }

    private suspend fun offsetPage(query: AdmittedQuery<Queryable<*>>, window: PageWindow.Offset): BackendPage {
        val request = searchRequest(query, query.query, totalSort(query)) {
            it.from(Math.toIntExact(window.offset)).size(window.limit).trackTotalHits { trackHits ->
                when {
                    !window.withTotal -> trackHits.enabled(false)
                    window.totalLimit != null -> trackHits.pastLimit(window.totalLimit!!)
                    else -> trackHits.enabled(true)
                }
            }
        }
        val hits = search(request, query.timeout).hits()
        val rows = hits.hits().map { it.record(query) }
        return if (window.withTotal) BackendPage(rows, hits.total()?.value() ?: 0) else BackendPage(rows)
    }

    /** A search_after window, without a point in time; each row's position is its hit's native sort values. */
    private suspend fun keysetPage(query: AdmittedQuery<Queryable<*>>, window: PageWindow.Keyset): BackendPage {
        val queryable = query.query
        val sort = ElasticsearchSortCompiler.compileCursor(queryable.sort, query)

        val after = window.after?.values?.map { value -> value?.let { it as FieldValue } ?: FieldValue.NULL }
        var userCursor = after != null
        val (rows, positions) = searchPages(window.limit, window.limit, after.orEmpty()) { size, searchAfter ->
            val withUserCursor = userCursor
            userCursor = false
            val request = searchRequest(query, queryable, sort) {
                it.size(size).trackTotalHits { trackHits -> trackHits.enabled(false) }
                if (searchAfter.isEmpty()) it else it.searchAfter(searchAfter)
            }
            try {
                search(request, query.timeout)
            } catch (failure: ElasticsearchException) {
                if (withUserCursor && ElasticsearchFailures.isInvalidSearchAfter(failure)) {
                    throw QueryViolation.InvalidCursor.rejection()
                }
                throw failure
            }
        }.map {
            checkExecution(it.sort().size == queryable.sort.size) {
                "Elasticsearch hit sort values must match the sort."
            }
            it.record(query) to CursorPosition(it.sort())
        }.toList().unzip()
        return BackendPage(rows = rows, positions = positions)
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long = orMissing(query, { 0L }) {
        val filter = ElasticsearchFilterCompiler.compile(query.query.filter, query)
        val limit = query.query.limit
        val timeout = query.timeout
        if (limit == null && timeout == null) {
            client.count(CountRequest.of { it.index(indexName).query(filter) }).awaitElasticsearchQuery(null)
                .requireComplete().count()
        } else {
            // Elasticsearch's `_count` endpoint accepts no `timeout`, and a bounded count stops at `limit + 1`
            // matches: use `_search` with `size = 0` so both bounds run server-side.
            val request = SearchRequest.of {
                it.index(indexName).query(filter).size(0).allowPartialSearchResults(false)
                    .trackTotalHits { trackHits ->
                        if (limit != null) trackHits.pastLimit(limit) else trackHits.enabled(true)
                    }
                    .withTimeout(timeout)
            }
            search(request, timeout).hits().total()?.value() ?: 0L
        }
    }

    /** A missing index has no groups; without any, the core emits the empty summary, as it does over no records. */
    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        aggregationPager.execute(ElasticsearchAggregationCompiler.compile(query), window, query.timeout)
            .collect { emit(it) }
    }.orMissing(query)

    /**
     * A search of [queryable] over this index: the invariants every search request carries (the index, no partial
     * results, the compiled filter, [sort], the source filter and the query's timeout), then the caller's window.
     */
    private fun searchRequest(
        admitted: AdmittedQuery<*>,
        queryable: Queryable<*>,
        sort: List<SortOptions>,
        window: (SearchRequest.Builder) -> SearchRequest.Builder,
    ): SearchRequest = SearchRequest.of {
        it.index(indexName)
            .allowPartialSearchResults(false)
            .query(ElasticsearchFilterCompiler.compile(queryable.filter, admitted))
            .withTimeout(admitted.timeout)
        if (sort.isNotEmpty()) it.sort(sort)
        ElasticsearchProjectionCompiler.compile(queryable.projection, documents.payload, admitted)
            ?.let { sourceFilter -> it.source { source -> source.filter(sourceFilter) } }
        window(it)
    }

    /**
     * The sort of a list or an offset page: the query's, then the admitted model's tie-breakers
     * ([AdmittedQuery.tieBreakers]), so a page boundary never splits tied records nondeterministically.
     */
    private fun totalSort(query: AdmittedQuery<Queryable<*>>): List<SortOptions> {
        val sort = ElasticsearchSortCompiler.compile(query.query.sort, query)
        return sort + query.tieBreakers.map { tie ->
            val order = if (tie.direction == Sort.Direction.ASC) SortOrder.Asc else SortOrder.Desc
            SortOptions.of { it.field { sortField -> sortField.field(tie.field.path).order(order) } }
        }
    }

    /**
     * Hits tracked to `limit + 1`, so the core reads a total past [limit] as "at least". Elasticsearch's threshold is
     * an `int`: at `Int.MAX_VALUE` one more does not fit, and every hit is tracked instead, an exact total the core
     * reads the same way.
     */
    private fun TrackHits.Builder.pastLimit(limit: Int): ObjectBuilder<TrackHits> =
        if (limit == Int.MAX_VALUE) enabled(true) else count(limit + 1)

    private suspend fun search(request: SearchRequest, timeout: Duration?) =
        client.search(request, ObjectNode::class.java).awaitElasticsearchQuery(timeout).requireComplete(timeout)

    /** The record of this hit, with only what [query]'s projection keeps. */
    private fun Hit<ObjectNode>.record(
        query: AdmittedQuery<Queryable<*>>
    ): ObjectNode = ElasticsearchProjectionCompiler.project(
        query,
        documents.record(source() ?: throw QueryExecutionException("Elasticsearch hit is missing _source.")),
    )

    private fun emptyPage(window: PageWindow): BackendPage = when (window) {
        is PageWindow.Offset -> if (window.withTotal) BackendPage(emptyList(), 0) else BackendPage(emptyList())
        is PageWindow.Keyset -> BackendPage(emptyList(), positions = emptyList())
    }

    /**
     * [missing] when the index does not exist. A query admitted against the provisional schema of a missing index
     * that finds the index (created since, by the first write) is refused: its bindings for the paths the index did
     * not map are the logical model's, not the index's. The provisional schema is never cached.
     */
    private suspend fun <T> orMissing(query: AdmittedQuery<*>, missing: () -> T, block: suspend () -> T): T {
        before()
        val result = try {
            block()
        } catch (failure: ElasticsearchException) {
            if (!ElasticsearchFailures.isIndexNotFound(failure)) throw failure
            missed()
            return missing()
        }
        if (query.provisional) throw createdSinceAdmission()
        return result
    }

    /**
     * No rows when this flow's own search finds no index. Only this flow's failures are read: one its collector throws,
     * a missing index of the collector's own call included, passes through unchanged (`catch` sees upstream failures
     * only).
     */
    private fun Flow<ObjectNode>.orMissing(query: AdmittedQuery<*>): Flow<ObjectNode> = flow {
        before()
        var missing = false
        emitAll(
            catch { failure ->
                if (failure !is ElasticsearchException || !ElasticsearchFailures.isIndexNotFound(failure)) throw failure
                missed()
                missing = true
            },
        )
        if (!missing && query.provisional) throw createdSinceAdmission()
    }

    private fun createdSinceAdmission(): Throwable = QuerySchemaUnavailableException(
        "Elasticsearch index [$indexName] was created after the query was admitted against its provisional schema; " +
            "retry once its query schema follows the index.",
    )

    private companion object {
        /** The tie-breaker of a stream over a point in time: each shard's document order. */
        val SHARD_DOC_SORT: SortOptions = SortOptions.of {
            it.field { field -> field.field("_shard_doc").order(SortOrder.Asc) }
        }
    }
}

/** Converts an aggregation row built from response values; the core checks that it is standard JSON. */
internal fun Map<*, *>.toObjectNode(): ObjectNode = WowJson.mapper.valueToTree(this)
