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
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import org.apache.hc.core5.http.ContentTooLongException
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * An events index in memory behind a mocked [client], which answers the Sink's `_bulk` and `mget` requests as
 * Elasticsearch does: a `create` of a document that is there and an `index` whose sequence number is not the document's
 * are conflicts, an update of a document that is not there is of a missing one, and a read holds the document's
 * `_version`, one more with each write of it, and no more fields than it asks for. It keeps the requests.
 */
internal class EventsIndexFake {
    class Held(val source: ObjectNode, val seqNo: Long, val version: Long)

    val documents = HashMap<String, Held>()
    val bulks = mutableListOf<BulkRequest>()
    val reads = mutableListOf<MgetRequest>()

    /** The status and the error's type a write of the document of an id is refused with; null for none. */
    var refusal: (id: String) -> Pair<Int, String>? = { null }

    /** Whether the cluster's circuit breaker refuses a `_bulk` request whole, none of its items written. */
    var refusesWhole: (request: BulkRequest) -> Boolean = { false }

    /** The error's type a read of the document of an id fails with; null for none. */
    var unreadable: (id: String) -> String? = { null }

    /** Whether the copy a read meets lacks the document of an id, which its primary may hold. */
    var behind: (id: String) -> Boolean = { false }

    /** What another writer does once a read is answered, before the Sink writes. */
    var afterRead: () -> Unit = {}

    /** The most whole documents an answer holds in memory. */
    var fits: Int = Int.MAX_VALUE

    private var seqNo = 0L

    val client: ElasticsearchAsyncClient = mockk {
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
                mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
            )
        }
        every { indices() } returns indices
        every { bulk(any<BulkRequest>()) } answers {
            val request = firstArg<BulkRequest>().also(bulks::add)
            if (refusesWhole(request)) {
                CompletableFuture.failedFuture(ElasticsearchException("es/bulk", TOO_MUCH))
            } else {
                val items = request.operations().map(::write)
                CompletableFuture.completedFuture(
                    BulkResponse.of { it.errors(items.any { item -> item.error() != null }).took(1).items(items) },
                )
            }
        }
        every {
            mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
        } answers {
            val request = firstArg<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>()
                .apply(MgetRequest.Builder()).build().also(reads::add)
            if (request.sourceIncludes().isEmpty() && request.ids().size > fits) {
                CompletableFuture.failedFuture(ContentTooLongException("entity content is too long"))
            } else {
                val response = MgetResponse.of<ObjectNode> { it.docs(request.ids().map { id -> read(id, request.sourceIncludes()) }) }
                if (request.sourceIncludes().isEmpty()) afterRead()
                CompletableFuture.completedFuture(response)
            }
        }
    }

    /** The document of [id] is [source] from now on, whoever wrote it. */
    fun put(id: String, source: ObjectNode) {
        documents[id] = Held(source, ++seqNo, (documents[id]?.version ?: 0) + 1)
    }

    /** The ids of the documents each `_bulk` request writes back whole, a request of none left out. */
    fun replaced(): List<List<String>> = bulks
        .map { request -> request.operations().filter { it.isIndex }.map { checkNotNull(it.index<ObjectNode>().id()) } }
        .filter { it.isNotEmpty() }

    /** The ids each `mget` of attributes alone asks for: the Sink's look at the stream before a record. */
    fun looks(): List<List<String>> = reads.filter { it.sourceIncludes().isNotEmpty() }.map { it.ids() }

    /** The ids each `mget` of whole documents asks for. */
    fun wholeReads(): List<List<String>> = reads.filter { it.sourceIncludes().isEmpty() }.map { it.ids() }

    /** The document of [id], whole or, of [fields], those alone. */
    private fun read(id: String, fields: List<String>): MultiGetResponseItem<ObjectNode> {
        val error = unreadable(id)
        val held = documents[id]?.takeUnless { behind(id) }
        return MultiGetResponseItem.of { item ->
            if (error != null) {
                item.failure { it.index(INDEX).id(id).error { cause -> cause.type(error).reason(REASON) } }
            } else {
                item.result { result ->
                    held?.let {
                        val source = it.source.deepCopy()
                        result.source(if (fields.isEmpty()) source else source.retain(fields))
                            .seqNo(it.seqNo).primaryTerm(1).version(it.version)
                    }
                    result.index(INDEX).id(id).found(held != null)
                }
            }
        }
    }

    private fun write(operation: BulkOperation): BulkResponseItem = when {
        operation.isCreate -> operation.create<ObjectNode>().let { create ->
            val id = checkNotNull(create.id())
            answer(OperationType.Create, id, CONFLICT.takeIf { id in documents }) { put(id, create.document()) }
        }
        operation.isIndex -> operation.index<ObjectNode>().let { index ->
            val id = checkNotNull(index.id())
            answer(OperationType.Index, id, CONFLICT.takeIf { documents[id]?.seqNo != index.ifSeqNo() }) {
                put(id, index.document())
            }
        }
        else -> checkNotNull(operation.update<ObjectNode, Any>().id()).let { id ->
            answer(OperationType.Update, id, MISSING.takeIf { id !in documents }) {}
        }
    }

    private fun answer(type: OperationType, id: String, met: Pair<Int, String>?, write: () -> Unit): BulkResponseItem {
        val error = refusal(id) ?: met
        if (error == null) write()
        return BulkResponseItem.of { item ->
            item.operationType(type).index(INDEX).id(id).status(error?.first ?: OK)
            error?.let { (_, name) -> item.error(ErrorCause.of { it.type(name).reason(REASON) }) }
            item
        }
    }

    companion object {
        /** What Elasticsearch's free-form reason quotes: a value no message may repeat. */
        const val REASON = "Preview of field's value: '4111-1111'"
        private const val INDEX = "events"
        private const val OK = 200
        private val TOO_MUCH = ErrorResponse.of { response ->
            response.status(429).error { it.type("circuit_breaking_exception").reason(REASON) }
        }
        private val CONFLICT = 409 to "version_conflict_engine_exception"
        private val MISSING = 404 to "document_missing_exception"
    }
}
