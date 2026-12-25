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
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
import co.elastic.clients.elasticsearch.core.IndexRequest
import co.elastic.clients.elasticsearch.core.IndexResponse
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * [ElasticsearchSnapshotTables.tableOf] reads every registry field strictly as stored, refusing missing or wrong-typed
 * fields by record and field name, and [ElasticsearchSnapshotStore.removedUnder] bounds 409 retries to
 * [ElasticsearchSnapshotStore.MAX_ATTEMPTS] (#7956).
 */
class ElasticsearchSnapshotTablesTest {
    private val id = "wow_snapshot__shop__order"
    private val index = "wow_snapshot_table"
    private val storeName = "default"

    private fun validRecord(): ObjectNode = JsonNodeFactory.instance.objectNode()
        .put("revision", 2)
        .put("access_schema", "region:string")
        .put("epoch", 4)
        .put("rebuilding", true)
        .put("backfilled", false)
        .put("fill", "backfill")
        .put("removed", false)
        .put("generation", 3)
        .put("marks", 7L)

    @Test
    fun `tableOf reads a complete record and keeps unknown forward-compat fields allowed`() {
        val source = validRecord().put("future_flag", "v2")
        val table = ElasticsearchSnapshotTables.tableOf(source, id, index, storeName)
        table.assert().isEqualTo(
            SnapshotTable(
                revision = 2,
                accessSchema = "region:string",
                epoch = 4,
                rebuilding = true,
                backfilled = false,
                fill = SnapshotFill.BACKFILL,
                removed = false,
                generation = 3,
                marks = 7L,
            ),
        )
    }

    @Test
    fun `tableOf refuses any missing field, naming the record and the field`() {
        listOf(
            "revision",
            "access_schema",
            "epoch",
            "rebuilding",
            "backfilled",
            "fill",
            "removed",
            "generation",
            "marks",
        ).forEach { field ->
            val missing = validRecord().apply { remove(field) }
            val failure = assertThrows<IllegalStateException> {
                ElasticsearchSnapshotTables.tableOf(missing, id, index, storeName)
            }
            failure.message.assert()
                .contains(id)
                .contains(index)
                .contains(storeName)
                .contains(field)
        }
    }

    @Test
    fun `tableOf refuses wrong-typed or null fields, naming the record and the field`() {
        val wrongTyped = listOf(
            "revision" to validRecord().put("revision", "2"),
            "revision" to validRecord().put("revision", 1.5),
            "revision" to validRecord().putNull("revision"),
            "access_schema" to validRecord().put("access_schema", 1),
            "access_schema" to validRecord().putNull("access_schema"),
            "epoch" to validRecord().put("epoch", "4"),
            "epoch" to validRecord().put("epoch", Long.MAX_VALUE),
            "generation" to validRecord().put("generation", "1"),
            "generation" to validRecord().put("generation", Long.MAX_VALUE),
            "marks" to validRecord().put("marks", "7"),
            "marks" to validRecord().put("marks", 1.5),
            "marks" to validRecord().putNull("marks"),
            "rebuilding" to validRecord().put("rebuilding", "true"),
            "backfilled" to validRecord().put("backfilled", 1),
            "removed" to validRecord().put("removed", "false"),
            "fill" to validRecord().put("fill", 1),
        )
        wrongTyped.forEach { (field, source) ->
            val failure = assertThrows<IllegalStateException> {
                ElasticsearchSnapshotTables.tableOf(source, id, index, storeName)
            }
            failure.message.assert()
                .contains(id)
                .contains(index)
                .contains(field)
        }
    }

    @Test
    fun `removedUnder bounds 409 retries to MAX_ATTEMPTS and fails visibly`() {
        val getResponse = mockk<GetResponse<ObjectNode>> {
            every { found() } returns true
            every { source() } returns validRecord()
            every { seqNo() } returns 1L
            every { primaryTerm() } returns 1L
        }
        val conflict = ElasticsearchException(
            "index",
            ErrorResponse.of {
                it.status(ElasticsearchFailures.CONFLICT)
                    .error { err ->
                        err.type("version_conflict_engine_exception").reason("version conflict")
                    }
            },
        )
        val missingIndex = ElasticsearchException(
            "indices.get",
            ErrorResponse.of {
                it.status(ElasticsearchFailures.NOT_FOUND)
                    .error { err -> err.type("index_not_found_exception").reason("no such index") }
            },
        )
        val indicesClient = mockk<ElasticsearchIndicesAsyncClient> {
            every { get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>()) } answers {
                CompletableFuture.failedFuture<GetIndexResponse>(missingIndex)
            }
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indicesClient
            every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
                CompletableFuture.completedFuture(getResponse)
            }
            every { index(any<IndexRequest<ObjectNode>>()) } answers {
                CompletableFuture.failedFuture<IndexResponse>(conflict)
            }
        }
        val snapshotStore = ElasticsearchSnapshotStore(
            client = client,
            context = "shop",
            names = ElasticsearchNames(),
            ddl = Ddl.VALIDATE,
            store = storeName,
        )

        val failure = assertThrows<IllegalStateException> {
            runBlocking { snapshotStore.removedUnder("order") }
        }
        failure.message.assert()
            .contains(id)
            .contains(index)
            .contains("${ElasticsearchSnapshotStore.MAX_ATTEMPTS}")
        verify(exactly = ElasticsearchSnapshotStore.MAX_ATTEMPTS) {
            client.index(any<IndexRequest<ObjectNode>>())
        }
    }

    @Test
    fun `saveAll reports a bulk error by its Elasticsearch error type, never its free-form reason (#8115)`() {
        val secret = "secret-12a4"
        val preview = "failed to parse field [pin] of type [long]. Preview of field's value: '$secret'"
        val ref = me.ahoo.wow.api.aggregate.AggregateType("shop", "order").ref("t", "o-1")
        val docId = ElasticsearchNames.documentId(ref)
        val mgetItem = mockk<co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem<ObjectNode>> {
            every { isResult } returns true
            every { result() } returns mockk {
                every { found() } returns false
            }
        }
        val mgetResponse = mockk<co.elastic.clients.elasticsearch.core.MgetResponse<ObjectNode>> {
            every { docs() } returns listOf(mgetItem)
        }
        val bulkItem = co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem.of {
            it.operationType(co.elastic.clients.elasticsearch.core.bulk.OperationType.Create)
                .index(id)
                .id(docId)
                .status(400)
                .error(
                    co.elastic.clients.elasticsearch._types.ErrorCause.of { cause ->
                        cause.type("mapper_parsing_exception").reason(preview)
                    },
                )
        }
        val bulkResponse = co.elastic.clients.elasticsearch.core.BulkResponse.of {
            it.errors(true).took(1).items(listOf(bulkItem))
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns emptyIndices()
            every {
                mget(any<co.elastic.clients.elasticsearch.core.MgetRequest>(), ObjectNode::class.java)
            } returns CompletableFuture.completedFuture(mgetResponse)
            every {
                bulk(any<co.elastic.clients.elasticsearch.core.BulkRequest>())
            } returns CompletableFuture.completedFuture(bulkResponse)
        }
        val snapshotStore = ElasticsearchSnapshotStore(
            client = client,
            context = "shop",
            names = ElasticsearchNames(),
            ddl = Ddl.NONE,
            store = storeName,
        )
        val snapshot = me.ahoo.wow.spi.snapshot.SnapshotRecord(
            ref = ref,
            version = 1,
            schemaFingerprint = "fp",
            state = """{"pin":1}""",
            firstEventTime = 1L,
            lastEventTime = 1L,
        )
        val outcomes = runBlocking { snapshotStore.saveAll(listOf(snapshot)) }
        val failed = outcomes.single() as me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome.Failed
        failed.cause.assert().isInstanceOf(me.ahoo.wow.spi.StorageRefusedException::class.java)
        failed.cause.message.assert()
            .contains("mapper_parsing_exception")
            .doesNotContain(secret, "Preview of field's value")
    }

    private fun emptyIndices() = mockk<co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient> {
        every {
            getMapping(any<co.elastic.clients.elasticsearch.indices.GetMappingRequest>())
        } returns CompletableFuture.completedFuture(
            mockk<co.elastic.clients.elasticsearch.indices.GetMappingResponse> {
                every { mappings() } returns emptyMap()
            },
        )
    }
}
