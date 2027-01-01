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
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.transport.TransportException
import co.elastic.clients.transport.http.TransportHttpClient
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.apache.hc.core5.http.ContentTooLongException
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.util.concurrent.CompletableFuture

/** Unit tests for batched `_mget` [ElasticsearchSnapshotStore.loadAll] and [ElasticsearchGuardedDocuments.readAll]. */
class ElasticsearchSnapshotLoadAllTest {
    private val order = AggregateType("shop", "order")
    private val payment = AggregateType("shop", "payment")
    private val names = ElasticsearchNames()

    private fun snapshot(type: AggregateType, id: String, version: Int = 1): SnapshotRecord = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fp",
        state = """{"id":"$id"}""",
        firstEventTime = 10L,
        lastEventTime = 20L,
        appendId = "append-$version",
    )

    private fun emptyIndices(): ElasticsearchIndicesAsyncClient = mockk {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
    }

    private fun mgetResponse(index: String, items: List<Pair<String, ObjectNode?>>): MgetResponse<ObjectNode> =
        MgetResponse.of { resp ->
            resp.docs(
                items.map { (id, doc) ->
                    MultiGetResponseItem.of<ObjectNode> { item ->
                        item.result { res ->
                            res.index(index).id(id).found(doc != null)
                            if (doc != null) res.source(doc).seqNo(1L).primaryTerm(1L)
                            res
                        }
                    }
                },
            )
        }

    private fun esException(status: Int, type: String): ElasticsearchException = ElasticsearchException(
        "es/mget",
        ErrorResponse.of { resp -> resp.status(status).error(ErrorCause.of { it.type(type).reason(type) }) },
    )

    private fun removedTableResponse(): GetResponse<ObjectNode> {
        val doc = ElasticsearchSnapshotTables.document(
            null,
            me.ahoo.wow.spi.snapshot.SnapshotTable(
                1,
                fill = me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION,
                removed = true,
            ),
        )
        return mockk {
            every { found() } returns true
            every { source() } returns doc
            every { seqNo() } returns 1L
            every { primaryTerm() } returns 1L
        }
    }

    @Test
    fun `empty refs makes no requests and mismatched context rejects before calling Elasticsearch`(): Unit =
        runBlocking {
            val client = mockk<ElasticsearchAsyncClient>()
            val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE)

            store.loadAll(emptyList()).assert().isEmpty()

            val foreign = AggregateType("other", "order").ref("tenant", "o1")
            assertThrownBy<IllegalArgumentException> {
                runBlocking { store.loadAll(listOf(order.ref("tenant", "o1"), foreign)) }
            }
            verify(exactly = 0) { client.mget(any<MgetRequest>(), ObjectNode::class.java) }
            verify(exactly = 0) { client.get(any<GetRequest>(), ObjectNode::class.java) }
        }

    @Test
    fun `single distinct ref uses GET and multiple refs per type use one realtime _mget per type`(): Unit =
        runBlocking {
            val o1 = snapshot(order, "o1", 2)
            val o2 = snapshot(order, "o2", 4)
            val p1 = snapshot(payment, "p1", 1)
            val docsById = listOf(o1, o2, p1).associate {
                ElasticsearchNames.documentId(it.ref) to ElasticsearchSnapshotDocuments.document(it)
            }
            val mgetRequests = mutableListOf<MgetRequest>()
            val getRequests = mutableListOf<GetRequest>()
            val client = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns emptyIndices()
                every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<GetRequest>()
                    getRequests += req
                    val doc = docsById[req.id()]
                    CompletableFuture.completedFuture(
                        mockk<GetResponse<ObjectNode>> {
                            every { found() } returns (doc != null)
                            every { source() } returns doc
                            every { seqNo() } returns 1L
                            every { primaryTerm() } returns 1L
                        },
                    )
                }
                every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<MgetRequest>()
                    mgetRequests += req
                    CompletableFuture.completedFuture(
                        mgetResponse(checkNotNull(req.index()), req.ids().map { it to docsById[it] }),
                    )
                }
            }
            val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE)

            // Duplicate single ref uses GET once.
            store.loadAll(listOf(o1.ref, o1.ref)).assert().isEqualTo(mapOf(o1.ref to o1))
            getRequests.map { it.id() }.assert().containsExactly(ElasticsearchNames.documentId(o1.ref))
            mgetRequests.assert().isEmpty()

            // Multi-type batch: order (2 distinct + 1 absent + 1 duplicate) -> 1 _mget; payment (1 ref) -> 1 GET.
            getRequests.clear()
            val absent = order.ref("tenant", "missing")
            val loaded = store.loadAll(listOf(o1.ref, p1.ref, absent, o2.ref, o1.ref))
            loaded.assert().isEqualTo(mapOf(o1.ref to o1, o2.ref to o2, p1.ref to p1))
            mgetRequests.assert().hasSize(1)
            mgetRequests.single().realtime().assert().isTrue()
            mgetRequests.single().ids().assert().containsExactly(
                ElasticsearchNames.documentId(o1.ref),
                ElasticsearchNames.documentId(absent),
                ElasticsearchNames.documentId(o2.ref),
            )
            getRequests.map { it.id() }.assert().containsExactly(ElasticsearchNames.documentId(p1.ref))
        }

    @Test
    fun `loadAll skips types whose table was removed under its record`(): Unit = runBlocking {
        val o1 = snapshot(order, "o1", 1)
        val o2 = snapshot(order, "o2", 1)
        val orderIndex = names.snapshots("shop", "order")
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<GetRequest>()
                if (req.index() == names.snapshotTables && req.id() == orderIndex) {
                    CompletableFuture.completedFuture(removedTableResponse())
                } else {
                    error("unexpected get ${req.index()}/${req.id()}")
                }
            }
        }
        val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE)
        store.table(order)?.removed.assert().isTrue()

        store.loadAll(listOf(o1.ref, o2.ref)).assert().isEmpty()
        verify(exactly = 0) { client.mget(any<MgetRequest>(), ObjectNode::class.java) }
    }

    @Test
    fun `missing index top-level or per-item returns nulls without fallback GETs, other item failure falls back`():
        Unit = runBlocking {
        val index = names.snapshots("shop", "order")
        val o1 = snapshot(order, "o1", 1)
        val o2 = snapshot(order, "o2", 2)
        val id1 = ElasticsearchNames.documentId(o1.ref)
        val id2 = ElasticsearchNames.documentId(o2.ref)

        // 1. Top-level index_not_found_exception returns nulls without calling GET.
        val topLevelClient = mockk<ElasticsearchAsyncClient> {
            every { mget(any<MgetRequest>(), ObjectNode::class.java) } returns
                CompletableFuture.failedFuture(esException(404, "index_not_found_exception"))
        }
        val topLevelDocs = ElasticsearchGuardedDocuments(topLevelClient, Refresh.False) {}
        topLevelDocs.readAll(index, listOf(id1, id2)).assert().containsExactly(null, null)
        verify(exactly = 0) { topLevelClient.get(any<GetRequest>(), ObjectNode::class.java) }

        // 2. Per-item index_not_found_exception returns null directly; another failure falls back to GET.
        val doc2 = ElasticsearchSnapshotDocuments.document(o2)
        val perItemClient = mockk<ElasticsearchAsyncClient> {
            every { mget(any<MgetRequest>(), ObjectNode::class.java) } returns CompletableFuture.completedFuture(
                MgetResponse.of { resp ->
                    resp.docs(
                        listOf(
                            MultiGetResponseItem.of<ObjectNode> { item ->
                                item.failure { fail ->
                                    fail.index(index).id(id1)
                                        .error(ErrorCause.of { it.type("index_not_found_exception").reason("missing") })
                                }
                            },
                            MultiGetResponseItem.of<ObjectNode> { item ->
                                item.failure { fail ->
                                    fail.index(index).id(id2)
                                        .error(ErrorCause.of { it.type("node_disconnected_exception").reason("gone") })
                                }
                            },
                        ),
                    )
                },
            )
            every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<GetRequest>()
                req.id().assert().isEqualTo(id2)
                CompletableFuture.completedFuture(
                    mockk<GetResponse<ObjectNode>> {
                        every { found() } returns true
                        every { source() } returns doc2
                        every { seqNo() } returns 3L
                        every { primaryTerm() } returns 1L
                    },
                )
            }
        }
        val perItemDocs = ElasticsearchGuardedDocuments(perItemClient, Refresh.False) {}
        val read = perItemDocs.readAll(index, listOf(id1, id2))
        read[0].assert().isNull()
        read[1]?.seqNo.assert().isEqualTo(3L)
        verify(exactly = 1) { perItemClient.get(any<GetRequest>(), ObjectNode::class.java) }
    }

    @Test
    fun `readAll chunks by maxIds and bisects oversized responses`(): Unit = runBlocking {
        val index = names.snapshots("shop", "order")
        val snapshots = (1..5).map { snapshot(order, "o$it", it) }
        val docsById = snapshots.associate {
            ElasticsearchNames.documentId(it.ref) to ElasticsearchSnapshotDocuments.document(it)
        }
        val ids = snapshots.map { ElasticsearchNames.documentId(it.ref) }

        val chunksSeen = mutableListOf<List<String>>()
        val chunkClient = mockk<ElasticsearchAsyncClient> {
            every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<MgetRequest>()
                chunksSeen += req.ids()
                CompletableFuture.completedFuture(mgetResponse(index, req.ids().map { it to docsById[it] }))
            }
        }
        val chunkDocs = ElasticsearchGuardedDocuments(chunkClient, Refresh.False) {}
        chunkDocs.readAll(index, emptyList()).assert().isEmpty()
        assertThrownBy<IllegalArgumentException> { runBlocking { chunkDocs.readAll(index, ids, maxIds = 0) } }
        chunkDocs.readAll(index, ids, maxIds = 2).map { it?.source?.path("version")?.intValue() }
            .assert().containsExactly(1, 2, 3, 4, 5)
        chunksSeen.map { it.size }.assert().containsExactly(2, 2, 1)

        val response413 = mockk<TransportHttpClient.Response> {
            every { node() } returns null
            every { statusCode() } returns 413
            every { close() } just runs
        }
        val splittableFailures = listOf(
            IOException("body too large", ContentTooLongException("exceeds 100 MiB")),
            esException(429, "circuit_breaking_exception"),
            TransportException(response413, "Content Too Large", "es/mget"),
        )
        splittableFailures.forEach { failure ->
            val attempts = mutableListOf<Int>()
            val splitClient = mockk<ElasticsearchAsyncClient> {
                every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                    val req = firstArg<MgetRequest>()
                    attempts += req.ids().size
                    if (req.ids().size > 2) {
                        CompletableFuture.failedFuture(failure)
                    } else {
                        CompletableFuture.completedFuture(mgetResponse(index, req.ids().map { it to docsById[it] }))
                    }
                }
            }
            val result = ElasticsearchGuardedDocuments(splitClient, Refresh.False) {}.readAll(index, ids.take(4))
            result.map { it?.source?.path("version")?.intValue() }.assert().containsExactly(1, 2, 3, 4)
            attempts.assert().containsExactly(4, 2, 2)
        }
    }

    @Test
    fun `readAll rethrows unsplittable single-doc errors, cancellations, and response size mismatches`(): Unit =
        runBlocking {
            val index = names.snapshots("shop", "order")
            val o1 = snapshot(order, "o1", 1)
            val id1 = ElasticsearchNames.documentId(o1.ref)
            val id2 = ElasticsearchNames.documentId(order.ref("tenant", "o2"))
            val doc1 = ElasticsearchSnapshotDocuments.document(o1)
            val response413 = mockk<TransportHttpClient.Response> {
                every { node() } returns null
                every { statusCode() } returns 413
                every { close() } just runs
            }

            fun docsFor(future: CompletableFuture<MgetResponse<ObjectNode>>) = ElasticsearchGuardedDocuments(
                mockk { every { mget(any<MgetRequest>(), ObjectNode::class.java) } returns future },
                Refresh.False,
            ) {}

            assertThrownBy<StorageBusyException> {
                runBlocking {
                    docsFor(CompletableFuture.failedFuture(esException(429, "circuit_breaking_exception")))
                        .readAll(index, listOf(id1))
                }
            }
            assertThrownBy<StorageRefusedException> {
                runBlocking {
                    docsFor(CompletableFuture.failedFuture(TransportException(response413, "413", "es/mget")))
                        .readAll(index, listOf(id1))
                }
            }
            assertThrownBy<CancellationException> {
                runBlocking {
                    docsFor(CompletableFuture.failedFuture(CancellationException("stop")))
                        .readAll(index, listOf(id1, id2))
                }
            }
            assertThrownBy<IllegalStateException> {
                runBlocking {
                    docsFor(CompletableFuture.completedFuture(mgetResponse(index, listOf(id1 to doc1))))
                        .readAll(index, listOf(id1, id2))
                }
            }.hasMessageContaining("returned 1 items for 2 requested ids")
        }

    @Test
    fun `loadAll throws when any aggregate type fails with 503 or 429 instead of returning a partial map`(): Unit =
        runBlocking {
            val o1 = snapshot(order, "o1", 1)
            val o2 = snapshot(order, "o2", 2)
            val p1 = snapshot(payment, "p1", 1)
            val p2 = snapshot(payment, "p2", 2)
            val orderIndex = names.snapshots("shop", "order")
            val paymentIndex = names.snapshots("shop", "payment")
            val orderDocs = mapOf(
                ElasticsearchNames.documentId(o1.ref) to ElasticsearchSnapshotDocuments.document(o1),
                ElasticsearchNames.documentId(o2.ref) to ElasticsearchSnapshotDocuments.document(o2),
            )
            val failures = listOf(
                esException(503, "search_phase_execution_exception") to StorageUnavailableException::class.java,
                esException(429, "es_rejected_execution_exception") to StorageBusyException::class.java,
            )
            failures.forEach { (failure, expectedType) ->
                val client = mockk<ElasticsearchAsyncClient> {
                    every { indices() } returns emptyIndices()
                    every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                        val req = firstArg<MgetRequest>()
                        if (req.index() == orderIndex) {
                            CompletableFuture.completedFuture(
                                mgetResponse(orderIndex, req.ids().map { it to orderDocs[it] }),
                            )
                        } else {
                            req.index().assert().isEqualTo(paymentIndex)
                            CompletableFuture.failedFuture(failure)
                        }
                    }
                }
                val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE)
                assertThrownBy<Throwable> {
                    runBlocking { store.loadAll(listOf(o1.ref, o2.ref, p1.ref, p2.ref)) }
                }.isInstanceOf(expectedType)
            }
        }

    @Test
    fun `loadAll with 1001 refs chunks at default maxIds of 1000 and 1`(): Unit = runBlocking {
        val total = ElasticsearchGuardedDocuments.DEFAULT_MAX_MGET_IDS + 1
        val snapshots = (1..total).map { snapshot(order, "o$it", it) }
        val docsById = snapshots.associate {
            ElasticsearchNames.documentId(it.ref) to ElasticsearchSnapshotDocuments.document(it)
        }
        val chunkSizes = mutableListOf<Int>()
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<MgetRequest>()
                chunkSizes += req.ids().size
                CompletableFuture.completedFuture(
                    mgetResponse(checkNotNull(req.index()), req.ids().map { it to docsById[it] }),
                )
            }
        }
        val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE)
        val loaded = store.loadAll(snapshots.map { it.ref })
        chunkSizes.assert().containsExactly(ElasticsearchGuardedDocuments.DEFAULT_MAX_MGET_IDS, 1)
        loaded.size.assert().isEqualTo(total)
        loaded[snapshots.first().ref]?.version.assert().isEqualTo(1)
        loaded[snapshots.last().ref]?.version.assert().isEqualTo(total)
    }
}
