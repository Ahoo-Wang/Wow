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
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * An answer some of the index's shards are missing from fails [ElasticsearchSnapshotStore.pending] (#10644): Elasticsearch
 * answers `200` with the hits of the others, and a rebuild reads an empty page as the end of the table, so it would mark
 * a table rebuilt whose snapshots on the missing shard are not.
 */
class ElasticsearchSnapshotPendingIntegrityTest {
    private val type = AggregateType("shop", "order")
    private val searches = mutableListOf<SearchRequest>()

    /** A store whose index of two shards has [ids] pending, its refresh and its search answered as said. */
    private fun store(
        ids: List<String> = emptyList(),
        refreshFailed: Int = 0,
        searchFailed: Int = 0,
        timedOut: Boolean = false,
    ): ElasticsearchSnapshotStore {
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
                mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
            )
            every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
                CompletableFuture.completedFuture(
                    RefreshResponse.of {
                        it.shards { s -> s.total(SHARDS).successful(SHARDS - refreshFailed).failed(refreshFailed) }
                    },
                )
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indices
            every { search(any<SearchRequest>(), ObjectNode::class.java) } answers {
                searches += firstArg<SearchRequest>()
                CompletableFuture.completedFuture(
                    SearchResponse.of { answer ->
                        answer.took(1)
                            .timedOut(timedOut)
                            .shards { it.total(SHARDS).successful(SHARDS - searchFailed).failed(searchFailed) }
                            .hits { it.hits(ids.map(::hit)) }
                    },
                )
            }
        }
        return ElasticsearchSnapshotStore(client, ElasticsearchNames(), type.context, Ddl.NONE)
    }

    private fun hit(id: String): Hit<ObjectNode> = Hit.of {
        it.index(INDEX).id(id).source(
            JsonNodeFactory.instance.objectNode()
                .put(ElasticsearchSnapshotDocuments.TENANT_ID, "t")
                .put(ElasticsearchSnapshotDocuments.AGGREGATE_ID, id)
                .put(ElasticsearchSnapshotDocuments.VERSION, 2)
                .put(ElasticsearchSnapshotDocuments.CLAIM_EPOCH, 1)
                .put(ElasticsearchSnapshotDocuments.SCHEMA_FINGERPRINT, "fp-1"),
        )
    }

    private fun ElasticsearchSnapshotStore.scan(after: AggregateRef? = null): List<String> = runBlocking {
        pending(type, epoch = 3, after = after, limit = 10).map { it.ref.id }
    }

    @Test
    fun `a search a shard failed fails the scan, its first page and a later one`() {
        listOf(null, type.ref("t", "o-0")).forEach { after ->
            assertThrows<QueryExecutionException> { store(searchFailed = 1).scan(after) }
                .message.assert().contains("search failed on [1] shard(s)")
        }
        // The hits of the shards that did answer are no page either: those of the other sort among them.
        assertThrows<QueryExecutionException> { store(listOf("o-1"), searchFailed = 1).scan() }
    }

    @Test
    fun `a search that ran out of time fails the scan`() {
        assertThrows<StorageTimeoutException> { store(timedOut = true).scan() }
    }

    @Test
    fun `a refresh a shard failed fails the scan before it searches`() {
        assertThrows<StorageUnavailableException> { store(refreshFailed = 1).scan() }
            .message.assert().contains(INDEX, "1")
        searches.assert().isEmpty()
    }

    @Test
    fun `each page forbids partial results`() {
        store().scan()
        store().scan(type.ref("t", "o-0"))
        searches.map { it.allowPartialSearchResults() }.assert().containsExactly(false, false)
    }

    @Test
    fun `a whole answer after a whole refresh is the page`() {
        store(listOf("o-1", "o-2")).scan().assert().containsExactly("o-1", "o-2")
        store().scan().assert().isEmpty()
        // A page after a ref refreshes nothing, so a refresh that would fail does not touch it.
        store(listOf("o-3"), refreshFailed = 1).scan(type.ref("t", "o-2")).assert().containsExactly("o-3")
    }

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
        const val SHARDS = 2
    }
}
