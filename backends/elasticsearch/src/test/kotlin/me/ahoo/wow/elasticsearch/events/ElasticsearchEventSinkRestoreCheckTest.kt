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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.ShardStatistics
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.HitsMetadata
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * Unit coverage of [ElasticsearchEventSinkRestoreCheck] and default [SinkCheckpoints.holds] (#10329).
 */
class ElasticsearchEventSinkRestoreCheckTest {
    private val type = AggregateType("shop", "order")
    private val index = "wow_events__shop__order"
    private val ref = type.ref("t1", "order-9")

    private fun checkpoints(answer: Boolean?): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
        override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): Boolean? =
            answer
    }

    private fun searchResponse(
        source: ObjectNode? = null,
        timedOut: Boolean = false,
        failedShards: Int = 0,
    ): CompletableFuture<SearchResponse<ObjectNode>> {
        val hits = if (source == null) {
            emptyList()
        } else {
            listOf(Hit.of<ObjectNode> { it.index(index).id("doc-1").source(source) })
        }
        return CompletableFuture.completedFuture(
            SearchResponse.of { response ->
                response.took(1)
                    .timedOut(timedOut)
                    .shards(
                        ShardStatistics.of {
                            it.total(1).successful(1 - failedShards).skipped(0).failed(failedShards)
                        },
                    )
                    .hits(HitsMetadata.of { it.hits(hits) })
            },
        )
    }

    private fun refreshResponse(failedShards: Int = 0): CompletableFuture<RefreshResponse> =
        CompletableFuture.completedFuture(
            RefreshResponse.of { it.shards { s -> s.total(1).successful(1 - failedShards).failed(failedShards) } },
        )

    private fun <T> refused(status: Int, type: String): CompletableFuture<T> = CompletableFuture.failedFuture(
        ElasticsearchException(
            "es",
            ErrorResponse.of { err -> err.status(status).error(ErrorCause.of { it.type(type).reason(type) }) },
        ),
    )

    /** What the clients of [refreshable] were asked, in order; a test adds its searches itself. */
    private val asked = mutableListOf<String>()

    /** A client whose refreshes [answer] answers, and that searches as each test says. */
    private fun refreshable(
        answer: () -> CompletableFuture<RefreshResponse> = { refreshResponse() },
    ): ElasticsearchAsyncClient {
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
                asked += firstArg<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()
                    .apply(RefreshRequest.Builder()).build().index().joinToString(prefix = "refresh ")
                answer()
            }
        }
        return mockk { every { indices() } returns indices }
    }

    /** What a check of its own answers over an index found as [ensured], against a log that answers [held]. */
    private suspend fun refusal(
        client: ElasticsearchAsyncClient,
        held: Boolean? = false,
        ensured: ElasticsearchIndices.Ensured = ElasticsearchIndices.Ensured.PRESENT,
    ): String? = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(held)).refusal(ensured)

    private fun streamSource(
        tenantId: String? = ref.tenantId,
        aggregateId: String? = ref.id,
        version: Int? = 3,
        commandId: String? = "cmd-3",
        commitTime: Long? = 123_456L,
    ): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
        tenantId?.let { put(ElasticsearchEventDocuments.TENANT_ID, it) }
        aggregateId?.let { put(ElasticsearchEventDocuments.AGGREGATE_ID, it) }
        version?.let { put(ElasticsearchEventDocuments.VERSION, it) }
        commandId?.let { put(ElasticsearchEventDocuments.COMMAND_ID, it) }
        commitTime?.let { put(ElasticsearchEventDocuments.COMMIT_TIME, it) }
    }

    @Test
    fun `default SinkCheckpoints holds answers null`(): Unit = runBlocking {
        val bare = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
        }
        bare.holds(ref, 1, "cmd-1", 10L).assert().isNull()
    }

    @Test
    fun `missing, removed, or standalone sinks skip searching`(): Unit = runBlocking {
        val client = refreshable()
        refusal(client, ensured = ElasticsearchIndices.Ensured.MISSING).assert().isNull()
        refusal(client, ensured = ElasticsearchIndices.Ensured.REMOVED).assert().isNull()
        ElasticsearchEventSinkRestoreCheck(client, index, type, sinkCheckpoints = null)
            .refusal(ElasticsearchIndices.Ensured.PRESENT).assert().isNull()
        verify(exactly = 0) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
    }

    @Test
    fun `empty index, matching log, or unknown holds answer null`(): Unit = runBlocking {
        val client = refreshable()
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(source = null)
        refusal(client, held = false).assert().isNull()

        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
        refusal(client, held = true).assert().isNull()
        refusal(client, held = null).assert().isNull()
    }

    @Test
    fun `ahead-of-log newest stream refuses naming index, type, stream, delete step, and sink generation`(): Unit =
        runBlocking {
            val client = refreshable()
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
            val reason = refusal(client, held = false)
            reason.assert().isNotNull()
            reason!!.assert().contains(index)
            reason.assert().contains(type.toString())
            reason.assert().contains("$ref@3")
            reason.assert().contains("delete the concrete index")
            reason.assert().contains("sink.generation")
        }

    @Test
    fun `index_not_found_exception returns null while other search errors and incomplete shards throw`(): Unit =
        runBlocking {
            val client = refreshable()
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                refused(404, "index_not_found_exception")
            refusal(client).assert().isNull()

            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                CompletableFuture.failedFuture(IllegalStateException("cluster unreachable"))
            assertThrows<IllegalStateException> { refusal(client) }

            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                searchResponse(streamSource(), timedOut = true)
            assertThrows<StorageUnavailableException> { refusal(client) }

            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                searchResponse(streamSource(), failedShards = 1)
            assertThrows<StorageUnavailableException> { refusal(client) }
        }

    @Test
    fun `malformed newest document throws so startup warns instead of certifying`(): Unit = runBlocking {
        val client = refreshable()
        listOf(
            streamSource(tenantId = null),
            streamSource(version = null),
            streamSource(commitTime = null),
            streamSource().apply { put(ElasticsearchEventDocuments.TENANT_ID, 42) },
            streamSource().apply { put(ElasticsearchEventDocuments.VERSION, "3") },
            streamSource().apply { put(ElasticsearchEventDocuments.COMMIT_TIME, "123") },
        ).forEach { broken ->
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(broken)
            assertThrows<IllegalStateException> { refusal(client, held = true) }
        }
    }

    @Test
    fun `transient startup error keeps restore check pending for prepare and caches only once aligned`(): Unit =
        runBlocking {
            val client = refreshable()
            val check = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(false))

            // 1) Startup search fails transiently -> check stays unverified.
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                CompletableFuture.failedFuture(IllegalStateException("503 unavailable"))
            assertThrows<IllegalStateException> {
                check.refusal(ElasticsearchIndices.Ensured.PRESENT)
            }

            // 2) When ES recovers during prepare(), requireAligned detects ahead-of-log with a distinct systemic type
            // so SinkPreparationLifecycle logs and reports it even after a prior StorageUnavailableException outage.
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
            val refusal = assertThrows<ElasticsearchEventsIndexAheadException> {
                check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
            }
            refusal.assert().isInstanceOf(StorageUnavailableException::class.java)
            refusal.javaClass.name.assert().isNotEqualTo(StorageUnavailableException::class.java.name)
            refusal.message!!.assert().contains(index)
            refusal.message!!.assert().contains("$ref@3")
            refusal.message!!.assert().contains("sink.generation")

            // A second requireAligned call on the same instance must still refuse (verified was not flipped on refusal).
            assertThrows<ElasticsearchEventsIndexAheadException> {
                check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
            }

            // 3) Once aligned, verified caches the result so subsequent requireAligned skips searching ES again.
            val aligned = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(true))
            aligned.refusal(ElasticsearchIndices.Ensured.PRESENT).assert().isNull()
            aligned.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
            verify(exactly = 4) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
        }

    @Test
    fun `incomplete search throws StorageUnavailableException and check refreshes before searching`(): Unit =
        runBlocking {
            val client = refreshable()
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                searchResponse(streamSource(), timedOut = true)
            assertThrows<StorageUnavailableException> { refusal(client) }
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                searchResponse(streamSource(), failedShards = 1)
            assertThrows<StorageUnavailableException> { refusal(client) }
            asked.assert().containsExactly("refresh $index", "refresh $index")
        }

    @Test
    fun `the newest stream is searched for in every shard once the index is refreshed`(): Unit = runBlocking {
        val client = refreshable()
        val requests = mutableListOf<SearchRequest>()
        every { client.search(capture(requests), ObjectNode::class.java) } answers {
            asked += "search"
            searchResponse(streamSource())
        }
        refusal(client).assert().isNotNull()
        asked.assert().containsExactly("refresh $index", "search")
        val request = requests.single()
        request.index().assert().containsExactly(index)
        request.allowPartialSearchResults().assert().isEqualTo(false)
        request.trackTotalHits()!!.enabled().assert().isEqualTo(false)
    }

    @Test
    fun `an account that may not refresh samples what was last refreshed`(): Unit = runBlocking {
        val client = refreshable { refused(403, "security_exception") }
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
        refusal(client)!!.assert().contains("$ref@3")
    }

    @Test
    fun `an index gone at its refresh is absent, and a refresh that missed a shard decides nothing`(): Unit =
        runBlocking {
            val gone = refreshable { refused(404, "index_not_found_exception") }
            refusal(gone).assert().isNull()

            val partial = refreshable { refreshResponse(failedShards = 1) }
            assertThrows<StorageUnavailableException> { refusal(partial) }.message.assert().contains(index)

            val failing = refreshable { refused(500, "internal_server_error") }
            assertThrows<ElasticsearchException> { refusal(failing) }

            listOf(gone, partial, failing).forEach { client ->
                verify(exactly = 0) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
            }
        }

    @Test
    fun `a shard that is not ready is waited for, the index refreshed again before the next search`(): Unit =
        runBlocking {
            val client = refreshable()
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } answers {
                asked += "search"
                if (asked.size == 2) {
                    refused(503, "no_shard_available_action_exception")
                } else {
                    searchResponse(streamSource())
                }
            }
            refusal(client).assert().isNotNull()
            asked.assert().containsExactly("refresh $index", "search", "refresh $index", "search")
        }

    @Test
    fun `an index that vanished before the search is checked once it is back, and an empty one is not again`(): Unit =
        runBlocking {
            val client = refreshable()
            val check = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(false))
            // Startup found the index, and the search no longer did: that says nothing of the one that comes back.
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                refused(404, "index_not_found_exception")
            check.refusal(ElasticsearchIndices.Ensured.PRESENT).assert().isNull()

            // Restored by hand, from a backup of the index that is ahead of the log.
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
            assertThrows<ElasticsearchEventsIndexAheadException> {
                check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
            }

            // An index that holds no stream is aligned with any log.
            val empty = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(false))
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(source = null)
            repeat(2) { empty.requireAligned(ElasticsearchIndices.Ensured.PRESENT) }
            verify(exactly = 3) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
        }

    @Test
    fun `requireAligned fails when the index vanished, and passes once compared or with nothing to check`(): Unit =
        runBlocking {
            val client = refreshable()
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                refused(404, "index_not_found_exception")
            val check = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(true))
            repeat(2) {
                assertThrows<StorageUnavailableException> {
                    check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
                }.message.assert().contains(index).contains("vanished")
            }

            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
            repeat(2) { check.requireAligned(ElasticsearchIndices.Ensured.PRESENT) }
            verify(exactly = 3) { client.search(any<SearchRequest>(), ObjectNode::class.java) }

            // No index, or no host checkpoints: neither searches.
            val fresh = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints(false))
            fresh.requireAligned(ElasticsearchIndices.Ensured.MISSING)
            fresh.requireAligned(ElasticsearchIndices.Ensured.REMOVED)
            ElasticsearchEventSinkRestoreCheck(client, index, type, sinkCheckpoints = null)
                .requireAligned(ElasticsearchIndices.Ensured.PRESENT)
            verify(exactly = 3) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
        }

    @Test
    fun `an index that went missing is checked again when it is back`(): Unit = runBlocking {
        val client = refreshable()
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(streamSource())
        var held = true
        val checkpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
            override suspend fun holds(
                ref: AggregateRef,
                version: Int,
                commandId: String,
                commitTime: Long,
            ): Boolean = held
        }
        val check = ElasticsearchEventSinkRestoreCheck(client, index, type, checkpoints)
        check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
        held = false
        check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)

        // Restored by hand, from a backup of the index that is ahead of the log.
        check.forget()
        assertThrows<ElasticsearchEventsIndexAheadException> {
            check.requireAligned(ElasticsearchIndices.Ensured.PRESENT)
        }
    }
}
