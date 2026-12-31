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
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch._types.Result
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.DeleteRequest
import co.elastic.clients.elasticsearch.core.DeleteResponse
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
import co.elastic.clients.elasticsearch.core.IndexRequest
import co.elastic.clients.elasticsearch.core.IndexResponse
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
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildContext
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * What [ElasticsearchSnapshotRebuilds] sends, apart from a cluster: a retract's guarded write or delete and its
 * `refresh`, the search of `committedAfter`, and that no read makes an index.
 */
class ElasticsearchSnapshotRebuildsTest {
    private val type = AggregateType("shop", "order")
    private val names = ElasticsearchNames()
    private val index = names.snapshots("shop", "order")
    private val ref = type.ref("t1", "a")

    /** The stored snapshot of [ref], marked stale above its version, as each `get` reads it; null when there is none. */
    private var stored: ObjectNode? = ElasticsearchSnapshotDocuments.document(snapshot("a", 10), staleVersion = 12)
    private val stale = SnapshotTag(version = 10, epoch = 2, schemaFingerprint = "fp-10", staleVersion = 12)
    private var table: SnapshotTable? = null

    private val writes = mutableListOf<IndexRequest<ObjectNode>>()
    private val deletes = mutableListOf<DeleteRequest>()
    private val searches = mutableListOf<SearchRequest>()
    private var gets = 0
    private var refreshes = 0

    private var writeFailure: ElasticsearchException? = null
    private var refreshFailure: ElasticsearchException? = null
    private var searchFailure: ElasticsearchException? = null
    private var deleted = Result.Deleted
    private var hits = emptyList<AggregateRef>()
    private var failedShards = 0
    private var timedOut = false

    private val indices = mockk<ElasticsearchIndicesAsyncClient> {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
        every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
            refreshes++
            answer(refreshFailure) { RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } } }
        }
    }
    private val client = mockk<ElasticsearchAsyncClient> {
        every { indices() } returns this@ElasticsearchSnapshotRebuildsTest.indices
        every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
            gets++
            val request = firstArg<GetRequest>()
            val source = if (request.index() == index) {
                stored
            } else {
                table?.let { ElasticsearchSnapshotTables.document(null, it) }
            }
            CompletableFuture.completedFuture(
                mockk<GetResponse<ObjectNode>> {
                    every { found() } returns (source != null)
                    every { source() } returns source
                    every { seqNo() } returns 7L
                    every { primaryTerm() } returns 3L
                },
            )
        }
        every { index(any<IndexRequest<ObjectNode>>()) } answers {
            writes += firstArg<IndexRequest<ObjectNode>>()
            answer(writeFailure) { mockk<IndexResponse>() }
        }
        every { delete(any<DeleteRequest>()) } answers {
            deletes += firstArg<DeleteRequest>()
            answer(writeFailure) { mockk<DeleteResponse> { every { result() } returns deleted } }
        }
        every { search(any<SearchRequest>(), ObjectNode::class.java) } answers {
            searches += firstArg<SearchRequest>()
            answer(searchFailure) { page() }
        }
    }

    private fun <T> answer(failure: ElasticsearchException?, response: () -> T): CompletableFuture<T> =
        failure?.let { CompletableFuture.failedFuture<T>(it) } ?: CompletableFuture.completedFuture(response())

    /** What the search answers: [hits], whole unless [failedShards] or [timedOut] says otherwise. */
    private fun page(): SearchResponse<ObjectNode> = SearchResponse.of { answer ->
        answer.took(1)
            .timedOut(timedOut)
            .shards { it.total(1).successful(1 - failedShards).failed(failedShards) }
            .hits { it.hits(hits.map(::hit)) }
    }

    private fun hit(ref: AggregateRef): Hit<ObjectNode> = Hit.of {
        it.index(index).id(ElasticsearchNames.documentId(ref)).source(
            JsonNodeFactory.instance.objectNode()
                .put(ElasticsearchSnapshotDocuments.TENANT_ID, ref.tenantId)
                .put(ElasticsearchSnapshotDocuments.AGGREGATE_ID, ref.id),
        )
    }

    private fun failure(status: Int, type: String) = ElasticsearchException(
        "es",
        ErrorResponse.of { it.status(status).error(ErrorCause.of { cause -> cause.type(type).reason(type) }) },
    )

    private fun store(refresh: Refresh = Refresh.False) =
        ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, refresh = refresh)

    private fun snapshot(id: String, version: Int, epoch: Int = 2) = SnapshotRecord(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = 1_000L + version,
        epoch = epoch,
        appendId = "append-$version",
    )

    @Test
    fun `a retract that cannot change a document is refused before it reads one`(): Unit = runBlocking {
        val store = store()
        val lower = snapshot("a", 5)
        val clean = SnapshotTag(10, 2, "fp-10", null)
        store.retract(ref, clean, lower).assert().isFalse()
        store.retract(ref, clean, null).assert().isFalse()
        store.retract(ref, stale, snapshot("a", 10)).assert().isFalse()
        store.retract(ref, stale, snapshot("a", 11)).assert().isFalse()
        store.retract(ref, stale, snapshot("a", 5, epoch = 1)).assert().isFalse()
        assertThrows<IllegalArgumentException> { store.retract(ref, stale, snapshot("b", 5)) }
        assertThrows<IllegalArgumentException> {
            store.retract(AggregateType("other", "order").ref("t1", "a"), stale, null)
        }
        gets.assert().isZero()
    }

    @Test
    fun `a retract writes the older snapshot guarded by its read, its mark at the older version`(): Unit = runBlocking {
        store().retract(ref, stale, snapshot("a", 5)).assert().isTrue()
        val write = writes.single()
        write.index().assert().isEqualTo(index)
        write.id().assert().isEqualTo(ElasticsearchNames.documentId(ref))
        write.requireAlias().assert().isEqualTo(true)
        write.ifSeqNo().assert().isEqualTo(7L)
        write.ifPrimaryTerm().assert().isEqualTo(3L)
        write.document().assert().isEqualTo(ElasticsearchSnapshotDocuments.document(snapshot("a", 5), staleVersion = 5))

        // Another write beat it.
        writeFailure = failure(409, "version_conflict_engine_exception")
        store().retract(ref, stale, snapshot("a", 5)).assert().isFalse()
        deletes.assert().isEmpty()
    }

    @Test
    fun `a retract to nothing deletes the document guarded by its read`(): Unit = runBlocking {
        store().retract(ref, stale, null).assert().isTrue()
        val delete = deletes.single()
        delete.index().assert().isEqualTo(index)
        delete.id().assert().isEqualTo(ElasticsearchNames.documentId(ref))
        delete.ifSeqNo().assert().isEqualTo(7L)
        delete.ifPrimaryTerm().assert().isEqualTo(3L)
        writes.assert().isEmpty()

        deleted = Result.NotFound
        store().retract(ref, stale, null).assert().isFalse()
        listOf(
            409 to "version_conflict_engine_exception",
            404 to "document_missing_exception"
        ).forEach { (status, type) ->
            writeFailure = failure(status, type)
            store().retract(ref, stale, null).assert().describedAs(type).isFalse()
        }
        writeFailure = failure(404, "index_not_found_exception")
        assertThrows<MissingAliasException> { store().retract(ref, stale, null) }
        writeFailure = failure(500, "internal_server_error")
        assertThrows<ElasticsearchException> { store().retract(ref, stale, null) }
    }

    @Test
    fun `a retract leaves a document its tag does not name, and makes none where there is none`(): Unit = runBlocking {
        listOf(
            SnapshotTag(11, 2, "fp-10", 12),
            SnapshotTag(10, 1, "fp-10", 12),
            SnapshotTag(10, 2, "other", 12),
            SnapshotTag(10, 2, "fp-10", 13),
        ).forEach { tag ->
            store().retract(ref, tag, snapshot("a", 5)).assert().describedAs(tag.toString()).isFalse()
            store().retract(ref, tag, null).assert().describedAs(tag.toString()).isFalse()
        }
        stored = null
        store().retract(ref, stale, snapshot("a", 5)).assert().isFalse()
        store().retract(ref, stale, null).assert().isFalse()
        writes.assert().isEmpty()
        deletes.assert().isEmpty()
    }

    @Test
    fun `a retract waits for its refresh as the store says, but not within a background rebuild`(): Unit = runBlocking {
        val waiting = store(Refresh.WaitFor)
        waiting.retract(ref, stale, snapshot("a", 5)).assert().isTrue()
        waiting.retract(ref, stale, null).assert().isTrue()
        withContext(SnapshotRebuildContext) {
            waiting.retract(ref, stale, snapshot("a", 5)).assert().isTrue()
            waiting.retract(ref, stale, null).assert().isTrue()
        }
        writes.map { it.refresh() }.assert().containsExactly(Refresh.WaitFor, Refresh.False)
        deletes.map { it.refresh() }.assert().containsExactly(Refresh.WaitFor, Refresh.False)
    }

    @Test
    fun `committedAfter searches the exact time in key order, refreshing before the first page alone`(): Unit =
        runBlocking {
            hits = listOf(ref, type.ref("t2", "a"))
            store().committedAfter(type, CUTOFF, limit = 2).assert().isEqualTo(hits)
            refreshes.assert().isEqualTo(1)
            store().committedAfter(type, CUTOFF, after = hits.last(), limit = 2).assert().isEqualTo(hits)
            refreshes.assert().isEqualTo(1)

            searches.forEach { search ->
                search.index().assert().containsExactly(index)
                search.size().assert().isEqualTo(2)
                search.allowPartialSearchResults().assert().isEqualTo(false)
                val range = checkNotNull(search.query()).range().untyped()
                range.field().assert().isEqualTo(ElasticsearchSnapshotDocuments.LAST_EVENT_TIME)
                // As the long it is: a double would print another way, and lose the last digit of the next one.
                range.gt().toString().assert().isEqualTo("$CUTOFF")
                checkNotNull(search.source()).filter().includes().assert().containsExactly(
                    ElasticsearchSnapshotDocuments.TENANT_ID,
                    ElasticsearchSnapshotDocuments.AGGREGATE_ID,
                )
                search.sort().map { it.field().field() to it.field().order() }.assert().containsExactly(
                    ElasticsearchSnapshotDocuments.TENANT_ID to SortOrder.Asc,
                    ElasticsearchSnapshotDocuments.AGGREGATE_ID to SortOrder.Asc,
                )
            }
            searches[0].searchAfter().assert().isEmpty()
            searches[1].searchAfter().map { it.stringValue() }.assert().containsExactly("t2", "a")
        }

    @Test
    fun `committedAfter of a missing index lists none, whichever request finds it missing`(): Unit = runBlocking {
        refreshFailure = failure(404, "index_not_found_exception")
        store().committedAfter(type, 0L, limit = 2).assert().isEmpty()
        searches.assert().isEmpty()
        refreshFailure = null
        searchFailure = failure(404, "index_not_found_exception")
        store().committedAfter(type, 0L, limit = 2).assert().isEmpty()
        searches.assert().hasSize(1)
    }

    @Test
    fun `committedAfter of a table recorded removed neither refreshes nor searches`(): Unit = runBlocking {
        hits = listOf(ref)
        table = SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION)
        store().committedAfter(type, 0L, limit = 2).assert().containsExactly(ref)
        table = SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION, removed = true)
        searches.clear()
        refreshes = 0
        val store = store()
        store.committedAfter(type, 0L, limit = 2).assert().isEmpty()
        gets = 0
        // Remembered: neither a scan nor a retract asks the record again.
        store.committedAfter(type, 0L, limit = 2).assert().isEmpty()
        store.retract(ref, stale, snapshot("a", 5)).assert().isFalse()
        store.retract(ref, stale, null).assert().isFalse()
        gets.assert().isZero()
        refreshes.assert().isZero()
        searches.assert().isEmpty()
        writes.assert().isEmpty()
        deletes.assert().isEmpty()
    }

    @Test
    fun `committedAfter fails without the privilege to refresh, naming the index and the privilege`(): Unit =
        runBlocking {
            hits = listOf(ref)
            refreshFailure = failure(403, "security_exception")
            assertThrows<StorageRefusedException> { store().committedAfter(type, 0L, limit = 2) }
                .message.assert().contains(index).contains("maintenance")
            searches.assert().isEmpty()
            // As `pending` does. A page after a ref refreshes nothing, so it reads on.
            assertThrows<StorageRefusedException> { store().pending(type, epoch = 2, limit = 2) }
            store().committedAfter(type, 0L, after = type.ref("t1", "0"), limit = 2).assert().containsExactly(ref)
        }

    @Test
    fun `newest and outdated search on without the privilege to refresh`(): Unit = runBlocking {
        refreshFailure = failure(403, "security_exception")
        store().newest(type).assert().isEqualTo(SnapshotNewest.None)
        store().outdated(type, "fp").assert().isFalse()
        hits = listOf(ref)
        store().outdated(type, "fp").assert().isTrue()
        refreshes.assert().isEqualTo(3)
        searches.assert().hasSize(3)
    }

    @Test
    fun `committedAfter fails on an answer that is not whole, and on a page or a type it does not serve`(): Unit =
        runBlocking {
            hits = listOf(ref)
            failedShards = 1
            assertThrows<QueryExecutionException> { store().committedAfter(type, 0L, limit = 2) }
            failedShards = 0
            timedOut = true
            assertThrows<StorageTimeoutException> { store().committedAfter(type, 0L, limit = 2) }
            timedOut = false
            searchFailure = failure(500, "search_phase_execution_exception")
            assertThrows<ElasticsearchException> { store().committedAfter(type, 0L, limit = 2) }
            assertThrows<IllegalArgumentException> { store().committedAfter(type, 0L, limit = 0) }
            assertThrows<IllegalArgumentException> {
                store().committedAfter(AggregateType("other", "order"), 0L, limit = 1)
            }
        }

    private companion object {
        /** Above 2^53, where a double no longer tells a time from the next. */
        const val CUTOFF = 9_007_199_254_740_993L
    }
}
