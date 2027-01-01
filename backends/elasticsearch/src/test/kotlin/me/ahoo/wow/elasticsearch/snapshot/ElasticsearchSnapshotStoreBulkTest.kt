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
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture

/** Unit tests for byte-bounded `_bulk` chunking and non-transient HTTP 413 handling in [ElasticsearchSnapshotStore]. */
class ElasticsearchSnapshotStoreBulkTest {
    private val type = AggregateType("shop", "order")

    private fun snapshot(id: String, version: Int = 1, payloadSize: Int = 512): SnapshotRecord = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fp",
        state = """{"note":"${"a".repeat(payloadSize)}"}""",
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-$version",
    )

    private fun bulkItem(index: String, id: String, status: Int, errorType: String? = null): BulkResponseItem =
        BulkResponseItem.of { item ->
            item.operationType(OperationType.Create).index(index).id(id).status(status)
            errorType?.let { type -> item.error(ErrorCause.of { it.type(type).reason(type) }) }
            item
        }

    private fun notFoundMget(index: String, ids: List<String>): MgetResponse<ObjectNode> = MgetResponse.of { resp ->
        resp.docs(
            ids.map { id ->
                MultiGetResponseItem.of { item ->
                    item.result { it.index(index).id(id).found(false) }
                }
            },
        )
    }

    private fun emptyIndices(): ElasticsearchIndicesAsyncClient = mockk {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
    }

    @Test
    fun `rejects non-positive maxBulkBytes`() {
        assertThrownBy<IllegalArgumentException> {
            ElasticsearchSnapshotStore(mockk(), ElasticsearchNames(), "shop", ddl = Ddl.NONE, maxBulkBytes = 0)
        }
    }

    @Test
    fun `saveAll splits writes by maxBulkBytes, preserves outcome order, and retries conflicts across chunks`():
        Unit = runBlocking {
        val names = ElasticsearchNames()
        val index = names.snapshots("shop", "order")
        val sample = snapshot("o1", payloadSize = 600)
        val singleBytes = ElasticsearchBulk.entryBytes(
            ElasticsearchSnapshotDocuments.written(sample),
            ElasticsearchNames.documentId(sample.ref),
        ).toInt()
        // Allow at most 2 normal snapshots per _bulk request.
        val maxBulkBytes = singleBytes * 2 + 64

        val capturedBulks = mutableListOf<BulkRequest>()
        var conflictedOnce = false
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                val req = firstArg<MgetRequest>()
                CompletableFuture.completedFuture(notFoundMget(index, req.ids()))
            }
            every { bulk(any<BulkRequest>()) } answers {
                val req = firstArg<BulkRequest>()
                capturedBulks += req
                val items = req.operations().map { op ->
                    val id = checkNotNull(op.create<ObjectNode>().id())
                    if (id == "6:tenant:o3" && !conflictedOnce) {
                        conflictedOnce = true
                        bulkItem(index, id, 409, "version_conflict_engine_exception")
                    } else {
                        bulkItem(index, id, 201)
                    }
                }
                CompletableFuture.completedFuture(
                    BulkResponse.of { it.took(1).errors(items.any { item -> item.error() != null }).items(items) },
                )
            }
        }

        val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, maxBulkBytes = maxBulkBytes)
        val batch = listOf(
            snapshot("o1", payloadSize = 600),
            snapshot("o2", payloadSize = 600),
            snapshot("o3", payloadSize = 600),
            snapshot("o4", payloadSize = 600),
            snapshot("o5", payloadSize = 600),
        )
        val outcomes = store.saveAll(batch)

        outcomes.assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
        )
        // Round 1 splits 5 snapshots into [2, 2, 1]; Round 2 retries the single conflicted o3.
        capturedBulks.map { req -> req.operations().map { it.create<ObjectNode>().id() } }.assert().containsExactly(
            listOf("6:tenant:o1", "6:tenant:o2"),
            listOf("6:tenant:o3", "6:tenant:o4"),
            listOf("6:tenant:o5"),
            listOf("6:tenant:o3"),
        )
    }

    @Test
    fun `an oversized single snapshot runs in its own bulk and propagates HTTP 413 as non-transient`(): Unit =
        runBlocking {
            val names = ElasticsearchNames()
            val index = names.snapshots("shop", "order")
            val small = snapshot("o1", payloadSize = 100)
            val huge = snapshot("huge", payloadSize = 4_000)
            val smallBytes = ElasticsearchBulk.entryBytes(
                ElasticsearchSnapshotDocuments.written(small),
                ElasticsearchNames.documentId(small.ref),
            ).toInt()
            val maxBulkBytes = smallBytes * 2

            val capturedBulks = mutableListOf<BulkRequest>()
            val response413 = mockk<TransportHttpClient.Response> {
                every { node() } returns null
                every { statusCode() } returns 413
                every { close() } just runs
            }
            val transport413 = TransportException(response413, "Content Too Large", "es/bulk")
            val client = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns emptyIndices()
                every { mget(any<MgetRequest>(), ObjectNode::class.java) } answers {
                    CompletableFuture.completedFuture(notFoundMget(index, firstArg<MgetRequest>().ids()))
                }
                every { bulk(any<BulkRequest>()) } answers {
                    val req = firstArg<BulkRequest>()
                    capturedBulks += req
                    val ids = req.operations().map { checkNotNull(it.create<ObjectNode>().id()) }
                    if (ids == listOf("6:tenant:huge")) {
                        CompletableFuture.failedFuture(transport413)
                    } else {
                        val items = ids.map { bulkItem(index, it, 201) }
                        CompletableFuture.completedFuture(BulkResponse.of { it.took(1).errors(false).items(items) })
                    }
                }
            }

            val store = ElasticsearchSnapshotStore(client, names, "shop", ddl = Ddl.NONE, maxBulkBytes = maxBulkBytes)
            val thrown = assertThrownBy<StorageRefusedException> {
                runBlocking { store.saveAll(listOf(small, huge, snapshot("o2", payloadSize = 100))) }
            }
            thrown.isNotInstanceOf(StorageUnavailableException::class.java)
                .hasCause(transport413)
            // Small snapshot flushed first, then huge snapshot ran alone in its own 1-item _bulk.
            capturedBulks.map { req -> req.operations().map { it.create<ObjectNode>().id() } }.assert().containsExactly(
                listOf("6:tenant:o1"),
                listOf("6:tenant:huge"),
            )
        }
}
