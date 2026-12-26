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
import co.elastic.clients.elasticsearch._types.ErrorCause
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
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture

/**
 * Unit tests for [ElasticsearchSnapshotWriter] and internal refresh isolation: narrow `_source` head reads on `save` /
 * `saveAll` (reloading full `_source` only for `MarkStale`), multi-type batched `_bulk` requests, and `Refresh.False`
 * on `wow_snapshot_table`, `rewrite`, and `markStale` writes even when the store uses `Refresh.WaitFor`.
 */
class ElasticsearchSnapshotWriterTest {
    private val order = AggregateType("shop", "order")
    private val payment = AggregateType("shop", "payment")
    private val names = ElasticsearchNames()

    private fun snapshot(
        type: AggregateType,
        id: String,
        version: Int,
        stateRevision: Int = 1,
        epoch: Int = 1,
    ): SnapshotRecord = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fp",
        state = """{"id":"$id","secret":"keep-me"}""",
        firstEventTime = 10L,
        lastEventTime = 20L,
        stateRevision = stateRevision,
        epoch = epoch,
    )

    private fun headOnly(doc: ObjectNode): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
        ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS.forEach { field ->
            doc.get(field)?.let { set(field, it) }
        }
    }

    private fun emptyIndices(): ElasticsearchIndicesAsyncClient = mockk {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
    }

    private fun bulkItem(index: String, id: String, status: Int, errorType: String? = null): BulkResponseItem =
        BulkResponseItem.of { item ->
            item.operationType(OperationType.Index).index(index).id(id).status(status)
            errorType?.let { type -> item.error(ErrorCause.of { it.type(type).reason(type) }) }
            item
        }

    private fun mgetItem(index: String, id: String, doc: ObjectNode?, seqNo: Long = 1L): MultiGetResponseItem<ObjectNode> =
        MultiGetResponseItem.of { item ->
            item.result { res ->
                res.index(index).id(id).found(doc != null)
                doc?.let { res.source(it).seqNo(seqNo).primaryTerm(1L) }
                res
            }
        }

    @Test
    fun `save reads SAVE_HEAD_FIELDS on normal writes and reloads full _source on MarkStale without losing state`():
        Unit = runBlocking {
        val existing = snapshot(order, "o1", version = 2, stateRevision = 2, epoch = 2)
        val fullDoc = ElasticsearchSnapshotDocuments.document(existing)
        val getRequests = mutableListOf<GetRequest>()
        val indexedDocs = mutableListOf<ObjectNode>()
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<GetRequest>()
                getRequests += req
                val doc = if (req.sourceIncludes().isEmpty()) fullDoc else headOnly(fullDoc)
                CompletableFuture.completedFuture(
                    mockk<GetResponse<ObjectNode>> {
                        every { found() } returns true
                        every { source() } returns doc
                        every { seqNo() } returns 7L
                        every { primaryTerm() } returns 1L
                    },
                )
            }
            every { index(any<IndexRequest<ObjectNode>>()) } answers {
                val req = firstArg<IndexRequest<ObjectNode>>()
                indexedDocs += checkNotNull(req.document())
                req.refresh().assert().isEqualTo(Refresh.WaitFor)
                CompletableFuture.completedFuture(mockk<IndexResponse>())
            }
        }
        val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, refresh = Refresh.WaitFor)

        // 1. Keep path: reads only SAVE_HEAD_FIELDS once, no write.
        store.save(snapshot(order, "o1", version = 2, stateRevision = 2, epoch = 2))
            .assert().isEqualTo(SnapshotSaveOutcome.Refused)
        getRequests.map { it.sourceIncludes() }
            .assert().containsExactly(ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS)
        indexedDocs.assert().isEmpty()

        // 2. Normal Write path: reads only SAVE_HEAD_FIELDS once, writes full new snapshot.
        getRequests.clear()
        store.save(snapshot(order, "o1", version = 3, stateRevision = 2, epoch = 2))
            .assert().isEqualTo(SnapshotSaveOutcome.Written)
        getRequests.map { it.sourceIncludes() }
            .assert().containsExactly(ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS)
        indexedDocs.assert().hasSize(1)
        indexedDocs.single().path("version").intValue().assert().isEqualTo(3)

        // 3. Rare MarkStale path (older code with lower stateRevision writing higher version): reloads full _source so
        // state & tenant_id survive untouched with stale_version set.
        getRequests.clear()
        indexedDocs.clear()
        store.save(snapshot(order, "o1", version = 5, stateRevision = 1, epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        getRequests.map { it.sourceIncludes() }.assert().containsExactly(
            ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS,
            emptyList(),
        )
        val written = indexedDocs.single()
        written.path("stale_version").intValue().assert().isEqualTo(5)
        written.path("state").path("secret").stringValue().assert().isEqualTo("keep-me")
        written.path("tenant_id").stringValue().assert().isEqualTo("tenant")
    }

    @Test
    fun `saveAll combines multiple aggregate types into one multi-index _bulk and reloads full _source only for MarkStale`():
        Unit = runBlocking {
        val orderIndex = names.snapshots("shop", "order")
        val paymentIndex = names.snapshots("shop", "payment")
        val existingOrder = snapshot(order, "o1", version = 2, stateRevision = 2, epoch = 2)
        val fullOrderDoc = ElasticsearchSnapshotDocuments.document(existingOrder)
        val orderId = ElasticsearchNames.documentId(existingOrder.ref)
        val paymentSnap = snapshot(payment, "p1", version = 1, stateRevision = 1, epoch = 1)
        val paymentId = ElasticsearchNames.documentId(paymentSnap.ref)
        val mgetRequests = mutableListOf<MgetRequest>()
        val bulkRequests = mutableListOf<BulkRequest>()
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<MgetRequest>()
                mgetRequests += req
                val items = req.ids().map { id ->
                    val doc = if (req.index() == orderIndex && id == orderId) {
                        if (req.sourceIncludes().isEmpty()) fullOrderDoc else headOnly(fullOrderDoc)
                    } else {
                        null
                    }
                    mgetItem(checkNotNull(req.index()), id, doc, seqNo = 9L)
                }
                CompletableFuture.completedFuture(MgetResponse.of<ObjectNode> { it.docs(items) })
            }
            every { bulk(any<BulkRequest>()) } answers {
                val req = firstArg<BulkRequest>()
                bulkRequests += req
                val items = req.operations().map { op ->
                    val idx = if (op.isCreate) op.create<ObjectNode>().index() else op.index<ObjectNode>().index()
                    val id = if (op.isCreate) op.create<ObjectNode>().id() else op.index<ObjectNode>().id()
                    bulkItem(checkNotNull(idx), checkNotNull(id), 200)
                }
                CompletableFuture.completedFuture(BulkResponse.of { it.took(1).errors(false).items(items) })
            }
        }
        val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, refresh = Refresh.WaitFor)

        val outcomes = store.saveAll(listOf(snapshot(order, "o1", version = 5, stateRevision = 1), paymentSnap))
        outcomes.assert().containsExactly(SnapshotSaveOutcome.RefusedPending, SnapshotSaveOutcome.Written)
        mgetRequests.map { it.index() to it.sourceIncludes() }.assert().containsExactly(
            orderIndex to ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS,
            paymentIndex to ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS,
            orderIndex to emptyList(),
        )
        val bulk = bulkRequests.single()
        bulk.index().assert().isNull()
        bulk.requireAlias().assert().isTrue()
        bulk.refresh().assert().isEqualTo(Refresh.WaitFor)
        bulk.operations().map { op ->
            if (op.isCreate) {
                op.create<ObjectNode>().index() to op.create<ObjectNode>().id()
            } else {
                op.index<ObjectNode>().index() to op.index<ObjectNode>().id()
            }
        }.assert().containsExactly(paymentIndex to paymentId, orderIndex to orderId)
        val staleWritten = bulk.operations()[1].index<ObjectNode>().document()!!
        staleWritten.path("stale_version").intValue().assert().isEqualTo(5)
        staleWritten.path("state").path("secret").stringValue().assert().isEqualTo("keep-me")
    }

    @Test
    fun `internal writes replace, rewrite, and markStale always use Refresh False even under Refresh WaitFor`(): Unit =
        runBlocking {
            val snap = snapshot(order, "o1", version = 1, stateRevision = 1, epoch = 1)
            val snapDoc = ElasticsearchSnapshotDocuments.document(snap)
            val snapIndex = names.snapshots("shop", "order")
            val indexRequests = mutableListOf<IndexRequest<ObjectNode>>()
            val client = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns emptyIndices()
                every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<GetRequest>()
                    val doc = if (req.index() == snapIndex) snapDoc else null
                    CompletableFuture.completedFuture(
                        mockk<GetResponse<ObjectNode>> {
                            every { found() } returns (doc != null)
                            every { source() } returns doc
                            every { seqNo() } returns 1L
                            every { primaryTerm() } returns 1L
                        },
                    )
                }
                every { index(any<IndexRequest<ObjectNode>>()) } answers {
                    indexRequests += firstArg<IndexRequest<ObjectNode>>()
                    CompletableFuture.completedFuture(mockk<IndexResponse>())
                }
            }
            val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, refresh = Refresh.WaitFor)

            store.replace(order, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            store.rewrite(
                snap.copyWith(epoch = 2, stateRevision = 2),
                SnapshotTag(version = 1, epoch = 1, schemaFingerprint = "fp", staleVersion = null),
            ).assert().isTrue()
            store.markStale(snap.ref).assert().isTrue()

            indexRequests.assert().hasSize(3)
            indexRequests.map { it.refresh() }.assert().containsExactly(Refresh.False, Refresh.False, Refresh.False)

            // Under explicit Refresh.True (`immediate`), metadata/markStale stay False while rewrite honors True.
            indexRequests.clear()
            val immediateStore =
                ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, refresh = Refresh.True)
            immediateStore.replace(order, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            immediateStore.rewrite(
                snap.copyWith(epoch = 2, stateRevision = 2),
                SnapshotTag(version = 1, epoch = 1, schemaFingerprint = "fp", staleVersion = null),
            ).assert().isTrue()
            immediateStore.markStale(snap.ref).assert().isTrue()
            indexRequests.map { it.refresh() }.assert().containsExactly(Refresh.False, Refresh.True, Refresh.False)
        }

    @Test
    fun `saveOne gives up after MAX_ATTEMPTS conflicts and returns early if MarkStale becomes Keep on full reload`():
        Unit = runBlocking {
        val snapIndex = names.snapshots("shop", "order")
        val existing = snapshot(order, "o1", version = 2, stateRevision = 2, epoch = 2)
        val fullDoc = ElasticsearchSnapshotDocuments.document(existing)
        val newerFullDoc = ElasticsearchSnapshotDocuments.document(
            snapshot(order, "o1", version = 5, stateRevision = 2, epoch = 2),
        )
        // 1. MarkStale on head read -> concurrent write bumped version to 5 before full read -> becomes Keep!
        val raceClient = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<GetRequest>()
                val doc = if (req.sourceIncludes().isEmpty()) newerFullDoc else headOnly(fullDoc)
                CompletableFuture.completedFuture(
                    mockk<GetResponse<ObjectNode>> {
                        every { found() } returns true
                        every { source() } returns doc
                        every { seqNo() } returns 2L
                        every { primaryTerm() } returns 1L
                    },
                )
            }
        }
        val raceStore = ElasticsearchSnapshotStore(raceClient, names, "shop", ddl = Ddl.NONE)
        raceStore.save(snapshot(order, "o1", version = 5, stateRevision = 1, epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.Refused)

        // 2. Repeated 409 conflicts on saveOne exceed MAX_ATTEMPTS.
        val conflict = co.elastic.clients.elasticsearch._types.ElasticsearchException(
            "es/index",
            co.elastic.clients.elasticsearch._types.ErrorResponse.of { resp ->
                resp.status(409)
                    .error(ErrorCause.of { it.type("version_conflict_engine_exception").reason("conflict") })
            },
        )
        val conflictClient = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { get(any<GetRequest>(), ObjectNode::class.java) } returns CompletableFuture.completedFuture(
                mockk<GetResponse<ObjectNode>> { every { found() } returns false },
            )
            every { index(any<IndexRequest<ObjectNode>>()) } returns CompletableFuture.failedFuture(conflict)
        }
        val conflictStore = ElasticsearchSnapshotStore(conflictClient, names, "shop", ddl = Ddl.NONE)
        assertThrownBy<IllegalStateException> {
            runBlocking { conflictStore.save(snapshot(order, "o1", version = 1)) }
        }.hasMessageContaining(snapIndex)
            .hasMessageContaining("${ElasticsearchSnapshotStore.MAX_ATTEMPTS}")
    }

    @Test
    fun `saveRound returns early when MarkStale becomes Keep on full reload and gives up after MAX_ATTEMPTS`(): Unit =
        runBlocking {
            val orderIndex = names.snapshots("shop", "order")
            val existing = snapshot(order, "o1", version = 2, stateRevision = 2, epoch = 2)
            val fullDoc = ElasticsearchSnapshotDocuments.document(existing)
            val newerDoc = ElasticsearchSnapshotDocuments.document(
                snapshot(order, "o1", version = 5, stateRevision = 2, epoch = 2),
            )
            val raceClient = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns emptyIndices()
                every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<MgetRequest>()
                    val doc = if (req.sourceIncludes().isEmpty()) newerDoc else headOnly(fullDoc)
                    CompletableFuture.completedFuture(
                        MgetResponse.of<ObjectNode> { it.docs(req.ids().map { id -> mgetItem(orderIndex, id, doc) }) },
                    )
                }
            }
            val raceStore = ElasticsearchSnapshotStore(raceClient, names, "shop", ddl = Ddl.NONE)
            raceStore.saveAll(listOf(snapshot(order, "o1", version = 5, stateRevision = 1)))
                .assert().containsExactly(SnapshotSaveOutcome.Refused)

            val conflictClient = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns emptyIndices()
                every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<MgetRequest>()
                    CompletableFuture.completedFuture(
                        MgetResponse.of<ObjectNode> { it.docs(req.ids().map { id -> mgetItem(orderIndex, id, null) }) },
                    )
                }
                every { bulk(any<BulkRequest>()) } answers {
                    val req = firstArg<BulkRequest>()
                    val items = req.operations().map { op ->
                        bulkItem(orderIndex, checkNotNull(op.create<ObjectNode>().id()), 409, "version_conflict")
                    }
                    CompletableFuture.completedFuture(BulkResponse.of { it.took(1).errors(true).items(items) })
                }
            }
            val conflictStore = ElasticsearchSnapshotStore(conflictClient, names, "shop", ddl = Ddl.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { conflictStore.saveAll(listOf(snapshot(order, "o1", version = 1))) }
            }.hasMessageContaining(orderIndex)
                .hasMessageContaining("${ElasticsearchSnapshotStore.MAX_ATTEMPTS}")
        }
}
