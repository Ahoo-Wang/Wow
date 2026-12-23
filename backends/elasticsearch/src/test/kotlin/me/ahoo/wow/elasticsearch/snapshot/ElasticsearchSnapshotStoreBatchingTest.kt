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
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
import co.elastic.clients.elasticsearch.core.IndexRequest
import co.elastic.clients.elasticsearch.core.IndexResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * Unit tests for [ElasticsearchSnapshotStore] write batching, metadata-only `_mget`, batched `loadAll`, and refresh
 * isolation for `wow_snapshot_table` and rebuild maintenance writes.
 */
class ElasticsearchSnapshotStoreBatchingTest {
    private val context = "shop"
    private val orderType = AggregateType(context, "order")
    private val cartType = AggregateType(context, "cart")
    private val names = ElasticsearchNames("dev")
    private val orderIndex = names.snapshots(context, orderType.name)
    private val cartIndex = names.snapshots(context, cartType.name)
    private val tablesIndex = names.snapshotTables

    private fun snapshot(
        type: AggregateType,
        id: String,
        version: Int,
        stateRevision: Int = 1,
        state: String = """{"id":"$id","v":$version}""",
    ) = SnapshotRecord(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp",
        state = state,
        scope = Scope.NONE,
        firstEventTime = 1_000L,
        lastEventTime = 2_000L,
        stateRevision = stateRevision,
    )

    private fun storeWithMockClient(
        ddl: Ddl = Ddl.NONE,
        refresh: Refresh = Refresh.False,
    ): Pair<ElasticsearchSnapshotStore, ElasticsearchAsyncClient> {
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
                mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
            )
            every {
                get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
            } returns CompletableFuture.failedFuture<GetIndexResponse>(notFound())
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indices
        }
        return ElasticsearchSnapshotStore(client, names, context, ddl = ddl, refresh = refresh) to client
    }

    private fun notFound(): ElasticsearchException = ElasticsearchException(
        "indices.get",
        ErrorResponse.of {
            it.status(404).error(ErrorCause.of { c -> c.type("index_not_found_exception").reason("missing") })
        },
    )

    private fun mgetMissing(index: String, id: String): MultiGetResponseItem<ObjectNode> =
        MultiGetResponseItem.of { item ->
            item.result { res -> res.index(index).id(id).found(false) }
        }

    private fun mgetFound(
        index: String,
        id: String,
        source: ObjectNode,
        seqNo: Long = 1L,
        primaryTerm: Long = 1L,
    ): MultiGetResponseItem<ObjectNode> = MultiGetResponseItem.of { item ->
        item.result { res ->
            res.index(index).id(id).found(true).seqNo(seqNo).primaryTerm(primaryTerm).source(source)
        }
    }

    private fun metadataDoc(version: Int, stateRevision: Int, staleVersion: Int? = null): ObjectNode =
        JsonNodeFactory.instance.objectNode().apply {
            put(ElasticsearchSnapshotDocuments.VERSION, version)
            put(ElasticsearchSnapshotDocuments.STATE_REVISION, stateRevision)
            staleVersion?.let { put(ElasticsearchSnapshotDocuments.STALE_VERSION, it) }
        }

    private fun stubBulkOk(client: ElasticsearchAsyncClient, recorded: MutableList<BulkRequest>) {
        every { client.bulk(any<BulkRequest>()) } answers {
            val req = firstArg<BulkRequest>()
            recorded += req
            val items = req.operations().map { op ->
                val isCreate = op.isCreate
                val index = if (isCreate) op.create<ObjectNode>().index() else op.index<ObjectNode>().index()
                val id = if (isCreate) op.create<ObjectNode>().id() else op.index<ObjectNode>().id()
                BulkResponseItem.of {
                    it.operationType(if (isCreate) OperationType.Create else OperationType.Index)
                        .index(index)
                        .id(id)
                        .status(if (isCreate) 201 else 200)
                }
            }
            CompletableFuture.completedFuture(BulkResponse.of { it.errors(false).took(1).items(items) })
        }
    }

    private fun stubGetByIndex(
        client: ElasticsearchAsyncClient,
        resolver: (GetRequest) -> ObjectNode?,
    ) {
        every { client.get(any<GetRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<GetRequest>()
            val doc = resolver(req)
            CompletableFuture.completedFuture(
                GetResponse.of<ObjectNode> {
                    it.index(req.index()).id(req.id()).found(doc != null)
                    if (doc != null) it.seqNo(1L).primaryTerm(1L).source(doc)
                    it
                },
            )
        }
    }

    @Test
    fun `saveAll combines snapshots across aggregate types into one multi-index mget and one multi-index bulk`():
        Unit = runBlocking {
        val (store, client) = storeWithMockClient(ddl = Ddl.NONE, refresh = Refresh.WaitFor)
        val mgetRequests = mutableListOf<MgetRequest>()
        val bulkRequests = mutableListOf<BulkRequest>()
        every { client.get(any<GetRequest>(), ObjectNode::class.java) } answers {
            error("unexpected full GET on normal update path")
        }
        every { client.mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<MgetRequest>()
            mgetRequests += req
            val items = req.docs().map { doc ->
                if (doc.index() == orderIndex) {
                    mgetFound(orderIndex, doc.id(), metadataDoc(version = 1, stateRevision = 1), seqNo = 5L)
                } else {
                    mgetMissing(cartIndex, doc.id())
                }
            }
            CompletableFuture.completedFuture(MgetResponse.of<ObjectNode> { it.docs(items) })
        }
        stubBulkOk(client, bulkRequests)

        val orderSnap = snapshot(orderType, "o1", version = 2)
        val cartSnap = snapshot(cartType, "c1", version = 1)
        store.saveAll(listOf(orderSnap, cartSnap)).assert()
            .containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.Written)

        mgetRequests.assert().hasSize(1)
        mgetRequests.single().sourceIncludes().assert().containsExactlyInAnyOrder(
            ElasticsearchSnapshotDocuments.VERSION,
            ElasticsearchSnapshotDocuments.STATE_REVISION,
            ElasticsearchSnapshotDocuments.STALE_VERSION,
        )
        mgetRequests.single().docs().map { it.index() to it.id() }.assert().containsExactly(
            orderIndex to ElasticsearchNames.documentId(orderSnap.ref),
            cartIndex to ElasticsearchNames.documentId(cartSnap.ref),
        )
        bulkRequests.assert().hasSize(1)
        val bulk = bulkRequests.single()
        bulk.index().assert().isNull()
        bulk.requireAlias().assert().isTrue()
        bulk.refresh().assert().isEqualTo(Refresh.WaitFor)
        bulk.operations()[0].index<ObjectNode>().apply {
            index().assert().isEqualTo(orderIndex)
            requireAlias().assert().isTrue()
            ifSeqNo().assert().isEqualTo(5L)
            ifPrimaryTerm().assert().isEqualTo(1L)
        }
        bulk.operations()[1].create<ObjectNode>().apply {
            index().assert().isEqualTo(cartIndex)
            requireAlias().assert().isTrue()
        }
    }

    @Test
    fun `saveAll isolates per-aggregate schema refusal while still batching valid aggregates together`():
        Unit = runBlocking {
        val refused = ElasticsearchException(
            "indices.get_mapping",
            ErrorResponse.of {
                it.status(403).error(ErrorCause.of { c -> c.type("security_exception").reason("denied") })
            },
        )
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { getMapping(any<GetMappingRequest>()) } answers {
                val idx = firstArg<GetMappingRequest>().index().single()
                if (idx == cartIndex) {
                    CompletableFuture.failedFuture(refused)
                } else {
                    CompletableFuture.completedFuture(mockk<GetMappingResponse> { every { mappings() } returns emptyMap() })
                }
            }
        }
        val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
        val store = ElasticsearchSnapshotStore(client, names, context, ddl = Ddl.NONE, refresh = Refresh.False)

        val mgetRequests = mutableListOf<MgetRequest>()
        val bulkRequests = mutableListOf<BulkRequest>()
        every { client.mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<MgetRequest>()
            mgetRequests += req
            CompletableFuture.completedFuture(
                MgetResponse.of<ObjectNode> { it.docs(req.docs().map { d -> mgetMissing(d.index()!!, d.id()) }) },
            )
        }
        stubBulkOk(client, bulkRequests)

        val outcomes = store.saveAll(
            listOf(snapshot(orderType, "o1", version = 1), snapshot(cartType, "c1", version = 1)),
        )
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        (outcomes[1] as SnapshotSaveOutcome.Failed).cause.assert().isSameAs(refused)
        mgetRequests.single().docs().map { it.index() }.assert().containsExactly(orderIndex)
        bulkRequests.single().operations().assert().hasSize(1)
    }

    @Test
    fun `saveAll retries only conflicted entries across indices on 409`(): Unit = runBlocking {
        val (store, client) = storeWithMockClient(ddl = Ddl.NONE)
        val mgetRequests = mutableListOf<MgetRequest>()
        val bulkRequests = mutableListOf<BulkRequest>()
        var attempt = 0
        every { client.mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<MgetRequest>()
            mgetRequests += req
            CompletableFuture.completedFuture(
                MgetResponse.of<ObjectNode> { it.docs(req.docs().map { d -> mgetMissing(d.index()!!, d.id()) }) },
            )
        }
        every { client.bulk(any<BulkRequest>()) } answers {
            val req = firstArg<BulkRequest>()
            bulkRequests += req
            attempt++
            val items = req.operations().mapIndexed { idx, op ->
                val create = op.create<ObjectNode>()
                if (attempt == 1 && idx == 0) {
                    BulkResponseItem.of {
                        it.operationType(OperationType.Create)
                            .index(create.index())
                            .id(create.id())
                            .status(409)
                            .error(ErrorCause.of { e -> e.type("version_conflict_engine_exception").reason("beat") })
                    }
                } else {
                    BulkResponseItem.of {
                        it.operationType(OperationType.Create).index(create.index()).id(create.id()).status(201)
                    }
                }
            }
            CompletableFuture.completedFuture(BulkResponse.of { it.errors(attempt == 1).took(1).items(items) })
        }

        val outcomes = store.saveAll(
            listOf(snapshot(orderType, "o1", version = 1), snapshot(cartType, "c1", version = 1)),
        )
        outcomes.assert().containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.Written)
        mgetRequests.assert().hasSize(2)
        mgetRequests[0].docs().assert().hasSize(2)
        mgetRequests[1].docs().map { it.index() }.assert().containsExactly(orderIndex)
        bulkRequests[1].operations().assert().hasSize(1)
    }

    @Test
    fun `saveAll fetches full source via targeted GET only on the rare higher-revision downgrade branch`():
        Unit = runBlocking {
        val (store, client) = storeWithMockClient(ddl = Ddl.NONE)
        val fullExisting = ElasticsearchSnapshotDocuments.document(
            snapshot(orderType, "o1", version = 2, stateRevision = 3, state = """{"important":"kept"}"""),
        )
        val getRequests = mutableListOf<GetRequest>()
        val bulkRequests = mutableListOf<BulkRequest>()

        every { client.mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
            val doc = firstArg<MgetRequest>().docs().single()
            CompletableFuture.completedFuture(
                MgetResponse.of<ObjectNode> {
                    it.docs(mgetFound(orderIndex, doc.id(), metadataDoc(version = 2, stateRevision = 3), seqNo = 9L))
                },
            )
        }
        every { client.get(any<GetRequest>(), ObjectNode::class.java) } answers {
            val req = firstArg<GetRequest>()
            getRequests += req
            CompletableFuture.completedFuture(
                GetResponse.of<ObjectNode> {
                    it.index(req.index()).id(req.id()).found(true).seqNo(10L).primaryTerm(2L).source(fullExisting)
                },
            )
        }
        stubBulkOk(client, bulkRequests)

        val outcomes = store.saveAll(listOf(snapshot(orderType, "o1", version = 5, stateRevision = 2)))
        outcomes.assert().containsExactly(SnapshotSaveOutcome.Refused)
        getRequests.assert().hasSize(1)
        getRequests.single().realtime().assert().isTrue()
        val writtenOp = bulkRequests.single().operations().single().index<ObjectNode>()
        writtenOp.ifSeqNo().assert().isEqualTo(10L)
        writtenOp.ifPrimaryTerm().assert().isEqualTo(2L)
        val writtenDoc = checkNotNull(writtenOp.document())
        writtenDoc.path(ElasticsearchSnapshotDocuments.STATE).path("important").stringValue().assert().isEqualTo("kept")
        writtenDoc.path(ElasticsearchSnapshotDocuments.STALE_VERSION).intValue().assert().isEqualTo(5)
        writtenDoc.path(ElasticsearchSnapshotDocuments.STATE_REVISION).intValue().assert().isEqualTo(3)
    }

    @Test
    fun `loadAll batches distinct refs across indices into one multi-index mget and preserves order`(): Unit =
        runBlocking {
            val (store, client) = storeWithMockClient(ddl = Ddl.NONE)
            val order1 = snapshot(orderType, "o1", version = 3)
            val cart1 = snapshot(cartType, "c1", version = 7)
            val missingRef = orderType.ref("t1", "missing")
            val unreadableRef = cartType.ref("t1", "future-schedule")
            val unreadableDoc = ElasticsearchSnapshotDocuments.document(snapshot(cartType, "future-schedule", 1))
                .apply {
                    putObject(ElasticsearchSnapshotDocuments.SCHEDULES)
                        .set("future", WowJson.mapper.readTree("""{"type":"future_rule_v99"}"""))
                }

            val mgetRequests = mutableListOf<MgetRequest>()
            every { client.get(any<GetRequest>(), ObjectNode::class.java) } answers {
                error("loadAll should batch via _mget, not call single GET")
            }
            every { client.mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<MgetRequest>()
                mgetRequests += req
                val items = req.docs().map { doc ->
                    when (doc.index() to doc.id()) {
                        orderIndex to ElasticsearchNames.documentId(order1.ref) ->
                            mgetFound(orderIndex, doc.id(), ElasticsearchSnapshotDocuments.document(order1))
                        cartIndex to ElasticsearchNames.documentId(cart1.ref) ->
                            mgetFound(cartIndex, doc.id(), ElasticsearchSnapshotDocuments.document(cart1))
                        cartIndex to ElasticsearchNames.documentId(unreadableRef) ->
                            mgetFound(cartIndex, doc.id(), unreadableDoc)
                        else -> mgetMissing(doc.index()!!, doc.id())
                    }
                }
                CompletableFuture.completedFuture(MgetResponse.of<ObjectNode> { it.docs(items) })
            }

            store.loadAll(emptyList()).assert().isEmpty()
            mgetRequests.assert().isEmpty()

            val loaded = store.loadAll(listOf(cart1.ref, missingRef, order1.ref, cart1.ref, unreadableRef))
            mgetRequests.assert().hasSize(1)
            mgetRequests.single().sourceIncludes().assert().isEmpty()
            mgetRequests.single().docs().assert().hasSize(4)
            loaded.keys.toList().assert().containsExactly(cart1.ref, order1.ref)
            loaded[cart1.ref]?.version.assert().isEqualTo(7)
            loaded[order1.ref]?.version.assert().isEqualTo(3)
        }

    @Test
    fun `wait-for refresh is never propagated to snapshot table registry or rebuild maintenance writes`():
        Unit = runBlocking {
        val (store, client) = storeWithMockClient(ddl = Ddl.NONE, refresh = Refresh.WaitFor)
        val recordedRefreshes = mutableListOf<Pair<String, Refresh?>>()
        val storedTableDoc = ElasticsearchSnapshotTables.document(
            null,
            SnapshotTable(1, rebuilding = false, backfilled = false, SnapshotFill.SUBSCRIPTION, removed = false, 1),
        )
        val storedOrderDoc = ElasticsearchSnapshotDocuments.document(snapshot(orderType, "o1", version = 1))
        var tableExists = false
        stubGetByIndex(client) { req ->
            when {
                req.index() == tablesIndex && tableExists -> storedTableDoc
                req.index() == orderIndex -> storedOrderDoc
                else -> null
            }
        }
        every { client.index(any<IndexRequest<ObjectNode>>()) } answers {
            val req = firstArg<IndexRequest<ObjectNode>>()
            recordedRefreshes += req.index() to req.refresh()
            if (req.index() == tablesIndex) tableExists = true
            CompletableFuture.completedFuture(mockk<IndexResponse>())
        }

        store.claim(orderType, 1, SnapshotFill.SUBSCRIPTION)
        store.markBackfilled(orderType, 1, 1)
        store.mark(orderType, 1, rebuilding = true, backfilled = null)
        store.renew(orderType, 2)
        store.removedUnder(orderType.name).assert().isTrue()
        store.rewrite(snapshot(orderType, "o1", version = 2)).assert().isTrue()
        store.markStale(orderType.ref("t1", "o1")).assert().isTrue()
        store.save(snapshot(orderType, "o1", version = 3)).assert().isTrue()

        recordedRefreshes.assert().containsExactly(
            tablesIndex to Refresh.False,
            tablesIndex to Refresh.False,
            tablesIndex to Refresh.False,
            tablesIndex to Refresh.False,
            tablesIndex to Refresh.False,
            orderIndex to Refresh.False,
            orderIndex to Refresh.False,
            orderIndex to Refresh.WaitFor,
        )
    }

    @Test
    fun `immediate refresh keeps Refresh True on rewrite and markStale while table writes stay Refresh False`():
        Unit = runBlocking {
        val (store, client) = storeWithMockClient(ddl = Ddl.NONE, refresh = Refresh.True)
        val recordedRefreshes = mutableListOf<Pair<String, Refresh?>>()
        val storedTableDoc = ElasticsearchSnapshotTables.document(
            null,
            SnapshotTable(1, rebuilding = false, backfilled = false, SnapshotFill.SUBSCRIPTION, removed = false, 1),
        )
        val storedOrderDoc = ElasticsearchSnapshotDocuments.document(snapshot(orderType, "o1", version = 1))
        var tableExists = false
        stubGetByIndex(client) { req ->
            when {
                req.index() == tablesIndex && tableExists -> storedTableDoc
                req.index() == orderIndex -> storedOrderDoc
                else -> null
            }
        }
        every { client.index(any<IndexRequest<ObjectNode>>()) } answers {
            val req = firstArg<IndexRequest<ObjectNode>>()
            recordedRefreshes += req.index() to req.refresh()
            if (req.index() == tablesIndex) tableExists = true
            CompletableFuture.completedFuture(mockk<IndexResponse>())
        }

        store.claim(orderType, 1, SnapshotFill.SUBSCRIPTION)
        store.rewrite(snapshot(orderType, "o1", version = 2)).assert().isTrue()
        store.markStale(orderType.ref("t1", "o1")).assert().isTrue()
        recordedRefreshes.assert().containsExactly(
            tablesIndex to Refresh.False,
            orderIndex to Refresh.True,
            orderIndex to Refresh.True,
        )
    }
}
