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
import co.elastic.clients.elasticsearch._types.ShardFailure
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate
import co.elastic.clients.elasticsearch._types.aggregations.CompositeAggregationSource
import co.elastic.clients.elasticsearch._types.aggregations.CompositeBucket
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest
import co.elastic.clients.elasticsearch.core.ClosePointInTimeResponse
import co.elastic.clients.elasticsearch.core.CountRequest
import co.elastic.clients.elasticsearch.core.CountResponse
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.OpenPointInTimeResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.transport.ElasticsearchTransportBase
import co.elastic.clients.transport.TransportOptions
import co.elastic.clients.transport.http.TransportHttpClient
import co.elastic.clients.util.NamedValue
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.elasticsearch.BoundedHttpClient
import me.ahoo.wow.elasticsearch.NoAnswerException
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationElement
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationMetric
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPager
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationPlan
import me.ahoo.wow.elasticsearch.query.aggregation.GROUP_AGGREGATION
import me.ahoo.wow.elasticsearch.query.aggregation.ROOT_AGGREGATION
import me.ahoo.wow.elasticsearch.query.aggregation.filterAggregationName
import me.ahoo.wow.elasticsearch.query.aggregation.nestedAggregationName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies [ElasticsearchQueryBackend] propagates [me.ahoo.wow.query.admission.AdmittedQuery.timeout] to all search,
 * count, aggregate, and PIT pagination requests, and maps server `timedOut()` and transport-level timeouts to
 * [StorageTimeoutException] (#8329).
 */
internal class ElasticsearchQueryTimeoutTest {
    private val documents = object : ElasticsearchQueryDocuments {
        override val payload = "state"
        override fun record(source: ObjectNode): ObjectNode = source
    }

    private fun emptySearchResponse(
        timedOut: Boolean = false,
        pitId: String? = null,
        took: Long = 0,
    ): SearchResponse<ObjectNode> =
        SearchResponse.of { response ->
            response.took(took).timedOut(timedOut)
                .shards { it.total(1).successful(1).failed(0) }
                .hits { it.hits(emptyList()).total { total -> total.value(5).relation(TotalHitsRelation.Eq) } }
                .apply { pitId?.let(::pitId) }
        }

    private fun summaryAggResponse(timedOut: Boolean = false): SearchResponse<Map<*, *>> =
        SearchResponse.of { response ->
            response.took(0).timedOut(timedOut)
                .shards { it.total(1).successful(1).failed(0) }
                .hits { it.hits(emptyList()) }
                .aggregations(
                    ROOT_AGGREGATION,
                    Aggregate.of { agg -> agg.filter { it.docCount(3L) } },
                )
        }

    private fun mockClient(
        captured: MutableList<SearchRequest>,
        searchResponse: () -> CompletableFuture<SearchResponse<ObjectNode>> = {
            CompletableFuture.completedFuture(emptySearchResponse())
        },
        aggResponse: () -> CompletableFuture<SearchResponse<Map<*, *>>> = {
            CompletableFuture.completedFuture(summaryAggResponse())
        },
        countResponse: () -> CompletableFuture<CountResponse> = {
            CompletableFuture.completedFuture(
                CountResponse.of { it.count(7L).shards { s -> s.total(1).successful(1).failed(0) } },
            )
        },
    ): ElasticsearchAsyncClient = mockk {
        every { search(any<SearchRequest>(), ObjectNode::class.java) } answers {
            captured += firstArg<SearchRequest>()
            searchResponse()
        }
        every { search(any<SearchRequest>(), Map::class.java) } answers {
            captured += firstArg<SearchRequest>()
            aggResponse()
        }
        every { count(any<CountRequest>()) } answers { countResponse() }
        every { openPointInTime(any<OpenPointInTimeRequest>()) } returns CompletableFuture.completedFuture(
            OpenPointInTimeResponse.of { it.id("pit-1").shards { s -> s.total(1).successful(1).failed(0) } },
        )
        every { closePointInTime(any<ClosePointInTimeRequest>()) } returns CompletableFuture.completedFuture(
            ClosePointInTimeResponse.of { it.succeeded(true).numFreed(1) },
        )
    }

    @Test
    fun `timeoutValue rounds sub-millisecond durations up to at least 1ms`() {
        timeoutValue(Duration.ofNanos(1)).assert().isEqualTo("1ms")
        timeoutValue(Duration.ofMillis(0)).assert().isEqualTo("1ms")
        timeoutValue(Duration.ofNanos(1_500_000)).assert().isEqualTo("2ms")
        timeoutValue(Duration.ofMillis(250)).assert().isEqualTo("250ms")
        timeoutValue(Duration.ofSeconds(3)).assert().isEqualTo("3000ms")
    }

    @Test
    fun `search, PIT stream, offset page, keyset page, count, and aggregate propagate query timeout`(): Unit =
        runBlocking {
            val captured = mutableListOf<SearchRequest>()
            val client = mockClient(captured)
            val backend =
                ElasticsearchQueryBackend(
                    QueryModelRef.Snapshot(AggregateType("shop", "cart")),
                    client,
                    "index",
                    documents
                )
            val timeout = Duration.ofMillis(1500)

            // 1. Bounded stream (direct search)
            val boundedList = QueryAdmission.Trusted.list(ListQuery(limit = 10), nativeSchema()).withTimeout(timeout)
            backend.stream(boundedList).toList().assert().isEmpty()

            // 2. Unbounded stream (PIT pager)
            val pitList = QueryAdmission.Trusted.list(ListQuery(), nativeSchema()).withTimeout(timeout)
            backend.stream(pitList).toList().assert().isEmpty()

            // 3. Offset page
            backend.page(boundedList, PageWindow.Offset(0, 10, withTotal = false))

            // 4. Keyset page
            backend.page(boundedList, PageWindow.Keyset(after = null, limit = 10))

            // 5. Unbounded count with timeout (uses _search size=0 with timeout)
            val timedCount = QueryAdmission.Trusted.count(CountQuery(), nativeSchema()).withTimeout(timeout)
            backend.count(timedCount).assert().isEqualTo(5L)

            // 6. Bounded count with timeout
            val boundedTimedCount =
                QueryAdmission.Trusted.count(CountQuery(limit = 100), nativeSchema()).withTimeout(timeout)
            backend.count(boundedTimedCount).assert().isEqualTo(5L)

            // 7. Aggregate (summary)
            val agg = QueryAdmission.Trusted.aggregate(
                AggregationQuery(metrics = listOf(AggregationMetric.Count(alias = "total"))),
                nativeSchema(),
            ).withTimeout(timeout)
            backend.aggregate(agg, GroupWindow.All).toList().size.assert().isEqualTo(1)

            captured.size.assert().isEqualTo(7)
            captured.forEach { request -> request.timeout().assert().isEqualTo("1500ms") }
            // Unbounded timed count tracks all hits; bounded timed count tracks limit + 1.
            captured[4].trackTotalHits()!!.enabled().assert().isTrue()
            captured[5].trackTotalHits()!!.count().assert().isEqualTo(101)

            // 8. Unbounded untimed count still uses _count directly
            val untimedCount = QueryAdmission.Trusted.count(CountQuery(), nativeSchema())
            backend.count(untimedCount).assert().isEqualTo(7L)
        }

    @Test
    @Suppress("LongMethod")
    fun `response timedOut maps to StorageTimeoutException with query timeout or took when untimed`(): Unit =
        runBlocking {
            val captured = mutableListOf<SearchRequest>()
            val client = mockClient(
                captured,
                searchResponse = {
                    CompletableFuture.completedFuture(
                        emptySearchResponse(timedOut = true, took = 420)
                    )
                },
                aggResponse = { CompletableFuture.completedFuture(summaryAggResponse(timedOut = true)) },
            )
            val backend =
                ElasticsearchQueryBackend(
                    QueryModelRef.Snapshot(AggregateType("shop", "cart")),
                    client,
                    "index",
                    documents
                )
            val timeout = Duration.ofSeconds(2)

            val timedQuery = QueryAdmission.Trusted.list(ListQuery(limit = 5), nativeSchema()).withTimeout(timeout)
            val timedError = assertThrows<StorageTimeoutException> { backend.stream(timedQuery).toList() }
            timedError.timeout.assert().isEqualTo(timeout)

            val pitTimedQuery = QueryAdmission.Trusted.list(ListQuery(), nativeSchema()).withTimeout(timeout)
            val pitError = assertThrows<StorageTimeoutException> { backend.stream(pitTimedQuery).toList() }
            pitError.timeout.assert().isEqualTo(timeout)

            val untimedQuery = QueryAdmission.Trusted.list(ListQuery(limit = 5), nativeSchema())
            val untimedError = assertThrows<StorageTimeoutException> { backend.stream(untimedQuery).toList() }
            untimedError.timeout.assert().isEqualTo(Duration.ofMillis(420))

            // Even a 0ms server took never reports 0ms when untimed (#10440).
            val zeroTookClient = mockClient(
                mutableListOf(),
                searchResponse = { CompletableFuture.completedFuture(emptySearchResponse(timedOut = true, took = 0)) },
            )
            val zeroTookBackend =
                ElasticsearchQueryBackend(
                    QueryModelRef.Snapshot(AggregateType("shop", "cart")),
                    zeroTookClient,
                    "index",
                    documents
                )
            assertThrows<StorageTimeoutException> { zeroTookBackend.stream(untimedQuery).toList() }
                .timeout.assert().isEqualTo(Duration.ofMillis(1))

            val aggQuery = QueryAdmission.Trusted.aggregate(
                AggregationQuery(metrics = listOf(AggregationMetric.Count(alias = "total"))),
                nativeSchema(),
            ).withTimeout(timeout)
            val aggError =
                assertThrows<StorageTimeoutException> { backend.aggregate(aggQuery, GroupWindow.All).toList() }
            aggError.timeout.assert().isEqualTo(timeout)

            // Offset page, keyset page, and timed count (unbounded and bounded) map timedOut -> StorageTimeoutException.
            assertThrows<StorageTimeoutException> {
                backend.page(timedQuery, PageWindow.Offset(0, 10, withTotal = false))
            }.timeout.assert().isEqualTo(timeout)
            assertThrows<StorageTimeoutException> {
                backend.page(timedQuery, PageWindow.Keyset(after = null, limit = 10))
            }.timeout.assert().isEqualTo(timeout)
            val timedCount = QueryAdmission.Trusted.count(CountQuery(), nativeSchema()).withTimeout(timeout)
            assertThrows<StorageTimeoutException> { backend.count(timedCount) }.timeout.assert().isEqualTo(timeout)
            val boundedTimedCount =
                QueryAdmission.Trusted.count(CountQuery(limit = 50), nativeSchema()).withTimeout(timeout)
            assertThrows<StorageTimeoutException> { backend.count(boundedTimedCount) }
                .timeout.assert().isEqualTo(timeout)

            // PIT opened for unbounded stream is still closed when the search times out.
            verify(exactly = 1) { client.closePointInTime(any<ClosePointInTimeRequest>()) }
        }

    @Test
    fun `aggregation pager maps timedOut responses to StorageTimeoutException and closes PIT on grouped timeout`(): Unit =
        runBlocking {
            val captured = mutableListOf<SearchRequest>()
            val termSource = CompositeAggregationSource.of {
                it.terms { terms -> terms.field("state.product").order(SortOrder.Asc) }
            }
            val timeout = Duration.ofMillis(600)
            val timedOutComposite = SearchResponse.of<Map<*, *>> { response ->
                response.took(600).timedOut(true)
                    .shards { it.total(1).successful(1).failed(0) }
                    .hits { it.hits(emptyList()) }
                    .aggregations(
                        ROOT_AGGREGATION,
                        Aggregate.of { agg -> agg.composite { it.buckets { b -> b.array(emptyList()) } } },
                    )
            }
            val client = mockClient(
                captured,
                aggResponse = { CompletableFuture.completedFuture(timedOutComposite) },
            )
            val pager = ElasticsearchAggregationPager(client, "index")

            val groupedPlan = aggPlan(groupSources = listOf(NamedValue.of("product", termSource)))
            assertThrows<StorageTimeoutException> {
                pager.execute(groupedPlan, GroupWindow.First(5), timeout).toList()
            }.timeout.assert().isEqualTo(timeout)
            assertThrows<StorageTimeoutException> {
                pager.execute(groupedPlan, GroupWindow.All, timeout).toList()
            }.timeout.assert().isEqualTo(timeout)

            val topNPlan = aggPlan(
                groupSources = listOf(NamedValue.of("product", termSource)),
                metricOrder = listOf(NamedValue.of("_count", SortOrder.Desc)),
            )
            assertThrows<StorageTimeoutException> {
                pager.execute(topNPlan, GroupWindow.First(3), timeout).toList()
            }.timeout.assert().isEqualTo(timeout)

            // Multi-page grouped plan opened a PIT and closed it on timeout.
            verify(exactly = 1) { client.closePointInTime(any<ClosePointInTimeRequest>()) }
        }

    @Test
    fun `transport and HTTP timeout exceptions report carried operation-timeout or elapsed wait, never the budget`():
        Unit = runBlocking {
        val budget = Duration.ofSeconds(10)
        val noAnswer = NoAnswerException(80.milliseconds, "Elasticsearch gave no answer within 80ms.")
        val wrappedNoAnswer = IOException("transport failed", noAnswer)
        val socketTimeout = SocketTimeoutException("read timed out")
        val wrappedSocket = IOException("transport failed", socketTimeout)
        val concurrentTimeout = TimeoutException("timed out")
        val wrappedTimeout = IOException("wrapped timeout", concurrentTimeout)
        val http408 = ElasticsearchException(
            "search",
            ErrorResponse.of { it.status(408).error { e -> e.type("timeout_exception").reason("timed out") } },
        )
        val http504 = ElasticsearchException(
            "search",
            ErrorResponse.of {
                it.status(
                    504
                ).error { e -> e.type("timeout_exception").reason("gateway timeout") }
            },
        )
        val http503 = ElasticsearchException(
            "search",
            ErrorResponse.of {
                it.status(
                    503
                ).error { e -> e.type("unavailable_shards_exception").reason("down") }
            },
        )
        val plainIo = IOException("connection reset")

        // BoundedHttpClient's NoAnswerException reports its carried operation-timeout, not the larger budget.
        listOf(noAnswer, wrappedNoAnswer).forEach { cause ->
            val error = assertThrows<StorageTimeoutException> {
                CompletableFuture.failedFuture<String>(cause).awaitElasticsearchQuery(budget)
            }
            error.timeout.assert().isEqualTo(Duration.ofMillis(80))
            error.cause.assert().isSameAs(cause)
        }

        // Unknown-bound transport and HTTP timeouts report elapsed wait (>= 1ms, below the 10s budget).
        listOf(socketTimeout, wrappedSocket, wrappedTimeout, concurrentTimeout, http408, http504).forEach { cause ->
            val error = assertThrows<StorageTimeoutException> {
                CompletableFuture.failedFuture<String>(cause).awaitElasticsearchQuery(budget)
            }
            error.timeout.assert().isGreaterThanOrEqualTo(Duration.ofMillis(1)).isLessThan(budget)
            error.cause.assert().isSameAs(cause)
        }

        // Without a query timeout budget, SocketTimeoutException, NoAnswerException, and 504 remain 503.
        listOf(noAnswer, socketTimeout, http504).forEach { cause ->
            assertThrows<StorageUnavailableException> {
                CompletableFuture.failedFuture<String>(cause).awaitElasticsearchQuery(null)
            }
        }
        // Non-timeout IO/ES errors remain StorageUnavailableException even with a query timeout.
        assertThrows<StorageUnavailableException> {
            CompletableFuture.failedFuture<String>(http503).awaitElasticsearchQuery(budget)
        }
        assertThrows<StorageUnavailableException> {
            CompletableFuture.failedFuture<String>(plainIo).awaitElasticsearchQuery(budget)
        }
        // Direct TimeoutException without budget reports elapsed time (>= 1ms), never Duration.ZERO.
        val noBudgetTimeout = assertThrows<StorageTimeoutException> {
            CompletableFuture.failedFuture<String>(concurrentTimeout).awaitElasticsearchQuery(null)
        }
        noBudgetTimeout.timeout.assert().isGreaterThanOrEqualTo(Duration.ofMillis(1)).isLessThan(budget)
    }

    @Test
    fun `unbounded count and search classify shard failures consistently through ElasticsearchFailures`(): Unit =
        runBlocking {
            fun shardFailure(
                type: String,
                status: String? = null,
                reason: String = type,
                causedBy: ErrorCause? = null,
            ): ShardFailure = ShardFailure.of { f ->
                f.shard(0).index("index").reason { r ->
                    r.type(type).reason(reason)
                    causedBy?.let(r::causedBy)
                    r
                }
                status?.let(f::status)
                f
            }

            fun countBackend(vararg failures: ShardFailure): ElasticsearchQueryBackend {
                val client = mockClient(
                    mutableListOf(),
                    countResponse = {
                        CompletableFuture.completedFuture(
                            CountResponse.of {
                                it.count(0L).shards { s ->
                                    s.total(2).successful(1).failed(1).failures(failures.toList())
                                }
                            },
                        )
                    },
                )
                return ElasticsearchQueryBackend(
                    QueryModelRef.Snapshot(AggregateType("shop", "cart")),
                    client,
                    "index",
                    documents
                )
            }

            fun searchBackend(vararg failures: ShardFailure, took: Long = 350): ElasticsearchQueryBackend {
                val client = mockClient(
                    mutableListOf(),
                    searchResponse = {
                        CompletableFuture.completedFuture(
                            SearchResponse.of { r ->
                                r.took(took).timedOut(false)
                                    .shards { s -> s.total(2).successful(1).failed(1).failures(failures.toList()) }
                                    .hits { h -> h.hits(emptyList()) }
                            },
                        )
                    },
                )
                return ElasticsearchQueryBackend(
                    QueryModelRef.Snapshot(AggregateType("shop", "cart")),
                    client,
                    "index",
                    documents
                )
            }

            val untimedCount = QueryAdmission.Trusted.count(CountQuery(), nativeSchema())
            val timedCount = untimedCount.withTimeout(Duration.ofSeconds(2))

            // 1. Unavailable shard (by cause type or status) -> StorageUnavailableException (503) on both _count & _search.
            val unavailableByType = shardFailure("no_shard_available_action_exception")
            val unavailableNotFound = shardFailure("shard_not_found_exception")
            val unavailableByCause = shardFailure(
                "search_phase_execution_exception",
                causedBy = ErrorCause.of { it.type("node_not_connected_exception").reason("gone") },
            )
            val unavailableByStatus = shardFailure("search_phase_execution_exception", status = "SERVICE_UNAVAILABLE")
            listOf(unavailableByType, unavailableNotFound, unavailableByCause, unavailableByStatus).forEach { failure ->
                assertThrows<StorageUnavailableException> { countBackend(failure).count(untimedCount) }
                assertThrows<StorageUnavailableException> { searchBackend(failure).count(timedCount) }
            }

            // 2. Busy shard (rejected execution / 429) -> StorageBusyException on both _count & _search.
            listOf(
                shardFailure("es_rejected_execution_exception"),
                shardFailure("search_phase_execution_exception", status = "TOO_MANY_REQUESTS"),
            ).forEach { failure ->
                assertThrows<StorageBusyException> { countBackend(failure).count(untimedCount) }
                assertThrows<StorageBusyException> { searchBackend(failure).count(timedCount) }
            }

            // 3. Shard timeout: StorageUnavailableException when untimed, StorageTimeoutException(took) when timed.
            listOf(
                shardFailure("timeout_exception"),
                shardFailure("receive_timeout_transport_exception"),
                shardFailure("search_phase_execution_exception", status = "REQUEST_TIMEOUT"),
            ).forEach { failure ->
                assertThrows<StorageUnavailableException> { countBackend(failure).count(untimedCount) }
                assertThrows<StorageTimeoutException> { searchBackend(failure).count(timedCount) }
                    .timeout.assert().isEqualTo(Duration.ofMillis(350))
            }

            // 4. maxClauseCount refusal -> QuerySchemaValidationException (StorageUnsupported, 400).
            val tooManyClauses = shardFailure("too_many_clauses", status = "BAD_REQUEST")
            assertThrows<QuerySchemaValidationException> { countBackend(tooManyClauses).count(untimedCount) }
            assertThrows<QuerySchemaValidationException> { searchBackend(tooManyClauses).count(timedCount) }

            // 5. Non-transient defect or empty failure details -> QueryExecutionException (500).
            val defect = shardFailure("query_shard_exception", status = "BAD_REQUEST")
            assertThrows<QueryExecutionException> { countBackend(defect).count(untimedCount) }
            assertThrows<QueryExecutionException> { countBackend().count(untimedCount) }
            assertThrows<QueryExecutionException> { searchBackend(defect).count(timedCount) }
        }

    @Test
    fun `aggregation pager propagates timeout across grouped, multi-page PIT, top-N, and root-group plans`(): Unit =
        runBlocking {
            val captured = mutableListOf<SearchRequest>()
            val termSource = CompositeAggregationSource.of {
                it.terms { terms -> terms.field("state.product").order(SortOrder.Asc) }
            }
            val timeout = Duration.ofMillis(900)
            val oneBucket = listOf(CompositeBucket.of { it.key("product", FieldValue.of("a")).docCount(1L) })
            val rootBucket = listOf(
                CompositeBucket.of { bucket ->
                    bucket.key("product", FieldValue.of("a")).docCount(1L).aggregations(
                        nestedAggregationName(0),
                        Aggregate.of { agg ->
                            agg.nested { nested ->
                                nested.docCount(1L).aggregations(
                                    filterAggregationName(0),
                                    Aggregate.of { f -> f.filter { it.docCount(1L) } },
                                )
                            }
                        },
                    )
                },
            )
            val afterA = mapOf("product" to FieldValue.of("a"))
            val responses = ArrayDeque(
                listOf(
                    compositeAggResponse(oneBucket, emptyMap()),
                    compositeAggResponse(oneBucket, afterA),
                    compositeAggResponse(emptyList(), emptyMap()),
                    topNAggResponse(),
                    compositeAggResponse(rootBucket, afterA),
                    compositeAggResponse(emptyList(), emptyMap()),
                ),
            )
            val client = mockClient(
                captured,
                aggResponse = { CompletableFuture.completedFuture(responses.removeFirst()) },
            )
            val pager = ElasticsearchAggregationPager(client, "index")

            val groupedPlan = aggPlan(groupSources = listOf(NamedValue.of("product", termSource)))
            pager.execute(groupedPlan, GroupWindow.First(5), timeout).toList().size.assert().isEqualTo(1)
            pager.execute(groupedPlan, GroupWindow.All, timeout).toList().size.assert().isEqualTo(1)

            val topNPlan = aggPlan(
                groupSources = listOf(NamedValue.of("product", termSource)),
                metricOrder = listOf(NamedValue.of("_count", SortOrder.Desc)),
            )
            pager.execute(topNPlan, GroupWindow.First(3), timeout).toList().assert().isEmpty()

            val rootPlan = aggPlan(
                elements = listOf(ElasticsearchAggregationElement("body", Query.of { it.matchAll { all -> all } })),
                rootSources = listOf(NamedValue.of("product", termSource)),
            )
            pager.execute(rootPlan, GroupWindow.All, timeout).toList().size.assert().isEqualTo(1)

            captured.size.assert().isEqualTo(6)
            captured.forEach { request -> request.timeout().assert().isEqualTo("900ms") }
        }

    @Test
    fun `a silent server reports operation-timeout when budget is above it, budget when below, and 503 when unbounded (#10440)`():
        Unit = runBlocking {
        val silent = object : TransportHttpClient {
            override fun performRequest(
                endpointId: String,
                node: TransportHttpClient.Node?,
                request: TransportHttpClient.Request,
                options: TransportOptions?,
            ): TransportHttpClient.Response = throw UnsupportedOperationException()

            override fun performRequestAsync(
                endpointId: String,
                node: TransportHttpClient.Node?,
                request: TransportHttpClient.Request,
                options: TransportOptions?,
            ): CompletableFuture<TransportHttpClient.Response> = CompletableFuture()

            override fun close() = Unit
        }
        fun backendOf(opTimeout: kotlin.time.Duration): ElasticsearchQueryBackend {
            val transport = object : ElasticsearchTransportBase(
                BoundedHttpClient(silent, opTimeout),
                null,
                JacksonJsonpMapper(),
            ) {}
            return ElasticsearchQueryBackend(
                QueryModelRef.Snapshot(AggregateType("shop", "cart")),
                ElasticsearchAsyncClient(transport),
                "index",
                documents,
            )
        }

        val listQuery = QueryAdmission.Trusted.list(ListQuery(limit = 5), nativeSchema())
        val countQuery = QueryAdmission.Trusted.count(CountQuery(limit = 5), nativeSchema())

        // Budget above operation-timeout: operation-timeout fires first and the error names operation-timeout, not budget.
        val shortOp = backendOf(80.milliseconds)
        val aboveBudget = Duration.ofMillis(500)
        assertThrows<QueryTimeoutException> { shortOp.list(listQuery.withTimeout(aboveBudget)).toList() }
            .timeout.assert().isEqualTo(Duration.ofMillis(80))
        assertThrows<QueryTimeoutException> { shortOp.countBounded(countQuery.withTimeout(aboveBudget)) }
            .timeout.assert().isEqualTo(Duration.ofMillis(80))

        // Budget below operation-timeout: core budget fires first and the error names the budget.
        val longOp = backendOf(500.milliseconds)
        val belowBudget = Duration.ofMillis(40)
        assertThrows<QueryTimeoutException> { longOp.list(listQuery.withTimeout(belowBudget)).toList() }
            .timeout.assert().isEqualTo(belowBudget)
        assertThrows<QueryTimeoutException> { longOp.countBounded(countQuery.withTimeout(belowBudget)) }
            .timeout.assert().isEqualTo(belowBudget)

        // Unbounded (timeout = null, i.e., configured 0): operation-timeout fails as 503 storage unavailable.
        assertThrows<QueryStorageUnavailableException> { shortOp.list(listQuery).toList() }
        assertThrows<QueryStorageUnavailableException> { shortOp.countBounded(countQuery) }
    }

    private fun aggPlan(
        elements: List<ElasticsearchAggregationElement> = emptyList(),
        groupSources: List<NamedValue<CompositeAggregationSource>> = emptyList(),
        metricOrder: List<NamedValue<SortOrder>> = emptyList(),
        rootSources: List<NamedValue<CompositeAggregationSource>> = emptyList(),
    ) = ElasticsearchAggregationPlan(
        rootQuery = Query.of { it.matchAll { all -> all } },
        elements = elements,
        groupSources = groupSources,
        metrics = listOf(ElasticsearchAggregationMetric.Count("count")),
        runtimeMappings = emptyMap(),
        effectiveSort = emptyList(),
        metricOrder = metricOrder,
        rootSources = rootSources,
    )

    private fun compositeAggResponse(
        buckets: List<CompositeBucket>,
        afterKey: Map<String, FieldValue>,
    ): SearchResponse<Map<*, *>> = SearchResponse.of { response ->
        response.took(0).timedOut(false)
            .shards { it.total(1).successful(1).failed(0) }
            .hits { it.hits(emptyList()) }
            .aggregations(
                ROOT_AGGREGATION,
                Aggregate.of { agg ->
                    agg.composite { comp ->
                        comp.buckets { b -> b.array(buckets) }
                            .apply { if (afterKey.isNotEmpty()) afterKey(afterKey) }
                    }
                },
            )
    }

    private fun topNAggResponse(): SearchResponse<Map<*, *>> = SearchResponse.of { response ->
        response.took(0).timedOut(false)
            .shards { it.total(1).successful(1).failed(0) }
            .hits { it.hits(emptyList()) }
            .aggregations(
                ROOT_AGGREGATION,
                Aggregate.of { root ->
                    root.filter { filter ->
                        filter.docCount(0L).aggregations(
                            GROUP_AGGREGATION,
                            Aggregate.of { group -> group.sterms { it.buckets { b -> b.array(emptyList()) } } },
                        )
                    }
                },
            )
    }
}
