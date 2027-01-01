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
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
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
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.BoundedTransport
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Unit tests for [ElasticsearchSnapshotStore.newest] edge cases (404, 403 fallback, removed table, future schedules). */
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

    private fun refreshResponse(failed: Int = 0): CompletableFuture<RefreshResponse> =
        CompletableFuture.completedFuture(RefreshResponse.of { it.shards(shards(failed)) })

    private fun searchResponse(
        source: ObjectNode?,
        timedOut: Boolean = false,
        failedShards: Int = 0,
    ): CompletableFuture<SearchResponse<ObjectNode>> {
        val hits = if (source == null) {
            HitsMetadata.of<ObjectNode> { it.hits(emptyList()) }
        } else {
            val hit = Hit.of<ObjectNode> { it.index("idx").id("doc-1").source(source) }
            HitsMetadata.of<ObjectNode> { it.hits(listOf(hit)) }
        }
        return CompletableFuture.completedFuture(
            SearchResponse.of { it.took(1).timedOut(timedOut).shards(shards(failedShards)).hits(hits) },
        )
    }

    private fun tableGetResponse(table: SnapshotTable?): CompletableFuture<GetResponse<ObjectNode>> =
        CompletableFuture.completedFuture(
            GetResponse.of { get ->
                get.index(names.snapshotTables).id(names.snapshots(context, type.name)).found(table != null)
                if (table != null) {
                    get.seqNo(1L).primaryTerm(1L).source(ElasticsearchSnapshotTables.document(null, table))
                }
                get
            },
        )

    private fun snapshot(): SnapshotRecord = SnapshotRecord(
        ref = type.ref("t1", "o-1"),
        version = 3,
        schemaFingerprint = "fp",
        state = """{"status":"paid"}""",
        scope = Scope("alice"),
        deleted = false,
        firstEventTime = 100L,
        lastEventTime = 300L,
        appendId = "append-3",
    )

    private fun mockClient(
        table: SnapshotTable? = null,
    ): Pair<ElasticsearchAsyncClient, ElasticsearchIndicesAsyncClient> {
        val client = mockk<ElasticsearchAsyncClient>()
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { client.indices() } returns indices
        every { client.get(any<GetRequest>(), ObjectNode::class.java) } returns tableGetResponse(table)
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
    fun `persisted removed table on a fresh store answers None without searching`(): Unit = runBlocking {
        val removed = SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION, removed = true)
        val (client, _) = mockClient(table = removed)
        val store = ElasticsearchSnapshotStore(client, names, context)

        store.newest(type).assert().isEqualTo(SnapshotNewest.None)
        verify(exactly = 0) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
    }

    @Test
    fun `forbidden refresh falls back to read-only search, verifies sort and handles 404 search`(): Unit =
        runBlocking {
            val (client, indices) = mockClient()
            val store = ElasticsearchSnapshotStore(client, names, context, ddl = Ddl.NONE)
            val expected = snapshot()
            val captured = slot<SearchRequest>()
            every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
                CompletableFuture.failedFuture(esException(403, "security_exception"))
            every { client.search(capture(captured), ObjectNode::class.java) } returns
                searchResponse(ElasticsearchSnapshotDocuments.document(expected))

            store.newest(type).assert().isEqualTo(SnapshotNewest.Found(expected))
            captured.captured.size().assert().isEqualTo(1)
            captured.captured.allowPartialSearchResults().assert().isEqualTo(false)
            captured.captured.sort().map { it.field().field() to it.field().order() }.assert().containsExactly(
                ElasticsearchSnapshotDocuments.LAST_EVENT_TIME to SortOrder.Desc,
                ElasticsearchSnapshotDocuments.VERSION to SortOrder.Desc,
            )

            // 403 refresh followed by 404 search answers None.
            every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
                CompletableFuture.failedFuture(esException(404, "index_not_found_exception"))
            store.newest(type).assert().isEqualTo(SnapshotNewest.None)
        }

    @Test
    fun `unreadable future schedules still answer Found so restore check catches them`(): Unit = runBlocking {
        val (client, indices) = mockClient()
        val store = ElasticsearchSnapshotStore(client, names, context)
        val base = snapshot()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            refreshResponse()
        val badSchedule = ElasticsearchSnapshotDocuments.document(base).apply {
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

        val result = store.newest(type)
        result.assert().isInstanceOf(SnapshotNewest.Found::class.java)
        val found = (result as SnapshotNewest.Found).snapshot
        found.ref.assert().isEqualTo(base.ref)
        found.version.assert().isEqualTo(base.version)
        found.lastEventTime.assert().isEqualTo(base.lastEventTime)
        found.scope.assert().isEqualTo(base.scope)
        found.operator.assert().isEqualTo(base.operator)
        found.schedules.assert().isEmpty()
    }

    @Test
    fun `failed shards, timed out search, unexpected errors and wrong context propagate`(): Unit = runBlocking {
        val (client, indices) = mockClient()
        val store = ElasticsearchSnapshotStore(client, names, context)

        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            CompletableFuture.failedFuture(esException(500, "internal_server_error"))
        assertThrows<ElasticsearchException> { store.newest(type) }

        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            refreshResponse(failed = 1)
        assertThrows<StorageUnavailableException> { store.newest(type) }

        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            refreshResponse()
        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
            searchResponse(null, failedShards = 1)
        assertThrows<StorageUnavailableException> { store.newest(type) }

        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
            searchResponse(null, timedOut = true)
        assertThrows<StorageUnavailableException> { store.newest(type) }

        every { client.search(any<SearchRequest>(), ObjectNode::class.java) } returns
            CompletableFuture.failedFuture(esException(500, "search_phase_execution_exception"))
        assertThrows<ElasticsearchException> { store.newest(type) }

        assertThrows<IllegalArgumentException> { store.newest(AggregateType("other", "order")) }
    }

    @Test
    fun `outdated runs on outdatedClient with 115s server timeout and 2-minute client bound`(): Unit = runBlocking {
        val (client, indices) = mockClient()
        val outdatedClient = mockk<ElasticsearchAsyncClient>()
        val captured = slot<SearchRequest>()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            refreshResponse()
        every { outdatedClient.search(capture(captured), ObjectNode::class.java) } returns searchResponse(null)

        val store = ElasticsearchSnapshotStore(
            client = client,
            names = names,
            context = context,
            operationTimeout = 30.seconds,
            outdatedClient = outdatedClient,
        )
        store.outdated(type, "0123456789abcdef").assert().isFalse()
        captured.captured.timeout().assert().isEqualTo("115000ms")
        verify(exactly = 0) { client.search(any<SearchRequest>(), ObjectNode::class.java) }

        val esStore = ElasticsearchStore(
            config = StoreConfig.of("es", ElasticsearchStoreProvider.TYPE),
            restClient = mockk(relaxed = true),
            names = names,
            operationTimeout = 50.milliseconds,
        )
        // outdatedClient uses at least 2 minutes even when store operationTimeout is much shorter.
        (esStore.outdatedClient._transport() as BoundedTransport).timeout.assert().isEqualTo(2.minutes)
    }
}
