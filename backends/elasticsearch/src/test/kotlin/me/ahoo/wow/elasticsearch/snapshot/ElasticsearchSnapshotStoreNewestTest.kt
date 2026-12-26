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

package me.ahoo.wow.elasticsearch.snapshot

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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/** Unit tests for [ElasticsearchSnapshotStore.newest] edge cases (404, 403 refresh fallback, malformed schedules). */
class ElasticsearchSnapshotStoreNewestTest {
    private val context = "shop"
    private val type = AggregateType(context, "order")
    private val names = ElasticsearchNames("test")

    private fun esException(status: Int, type: String): ElasticsearchException = ElasticsearchException(
        "es",
        ErrorResponse.of {
            it.status(status).error(ErrorCause.of { cause -> cause.type(type).reason(type) })
        },
    )

    private fun shards(failed: Int = 0): ShardStatistics =
        ShardStatistics.of { it.total(1).successful(1 - failed).skipped(0).failed(failed) }

    private fun refreshOk(): CompletableFuture<RefreshResponse> =
        CompletableFuture.completedFuture(RefreshResponse.of { it.shards(shards()) })

    private fun searchResponse(source: ObjectNode?): CompletableFuture<SearchResponse<ObjectNode>> {
        val hits = if (source == null) {
            HitsMetadata.of<ObjectNode> { it.hits(emptyList()) }
        } else {
            val hit = Hit.of<ObjectNode> { it.index("idx").id("doc-1").source(source) }
            HitsMetadata.of<ObjectNode> { it.hits(listOf(hit)) }
        }
        return CompletableFuture.completedFuture(
            SearchResponse.of { it.took(1).timedOut(false).shards(shards()).hits(hits) },
        )
    }

    private fun snapshot(): SnapshotRecord = SnapshotRecord(
        ref = type.ref("t1", "o-1"),
        version = 3,
        schemaFingerprint = "fp",
        state = """{"status":"paid"}""",
        scope = Scope("alice"),
        deleted = false,
        firstEventTime = 100L,
        lastEventTime = 300L,
    )

    private fun mockClient(): Pair<ElasticsearchAsyncClient, ElasticsearchIndicesAsyncClient> {
        val client = mockk<ElasticsearchAsyncClient>()
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { client.indices() } returns indices
        return client to indices
    }

    @Test
    fun `missing index answers None without creating anything`(): Unit = runBlocking {
        val (client, indices) = mockClient()
        val store = ElasticsearchSnapshotStore(client, names, context, ddl = Ddl.VALIDATE)
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            CompletableFuture.failedFuture(esException(404, "index_not_found_exception"))

        store.newest(type).assert().isEqualTo(SnapshotNewest.None)
        verify(exactly = 0) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
    }

    @Test
    fun `forbidden refresh falls back to read-only search and returns Found`(): Unit = runBlocking {
        val (client, indices) = mockClient()
        val store = ElasticsearchSnapshotStore(client, names, context, ddl = Ddl.NONE)
        val expected = snapshot()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            CompletableFuture.failedFuture(esException(403, "security_exception"))
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
            searchResponse(ElasticsearchSnapshotDocuments.document(expected))

        val result = store.newest(type)
        result.assert().isEqualTo(SnapshotNewest.Found(expected))
    }

    @Test
    fun `unexpected refresh or search errors propagate, and unreadable schedules answer None`(): Unit = runBlocking {
        val (client, indices) = mockClient()
        val store = ElasticsearchSnapshotStore(client, names, context)
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            CompletableFuture.failedFuture(esException(500, "internal_server_error"))
        assertThrows<ElasticsearchException> { store.newest(type) }

        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            refreshOk()
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
            CompletableFuture.failedFuture(esException(500, "search_phase_execution_exception"))
        assertThrows<ElasticsearchException> { store.newest(type) }

        val badSchedule = ElasticsearchSnapshotDocuments.document(snapshot()).apply {
            set(
                ElasticsearchSnapshotDocuments.SCHEDULES,
                JsonNodeFactory.instance.arrayNode().addObject()
                    .put(ElasticsearchSnapshotDocuments.SCHEDULE_KEY, "k")
                    .set(
                        ElasticsearchSnapshotDocuments.SCHEDULE_RULE,
                        JsonNodeFactory.instance.objectNode().put("type", "future-rule-kind"),
                    ),
            )
        }
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns searchResponse(badSchedule)
        store.newest(type).assert().isEqualTo(SnapshotNewest.None)

        assertThrows<IllegalArgumentException> { store.newest(AggregateType("other", "order")) }
    }
}
