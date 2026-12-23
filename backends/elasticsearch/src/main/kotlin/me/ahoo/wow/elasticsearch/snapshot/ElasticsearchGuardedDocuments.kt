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
import co.elastic.clients.elasticsearch._types.OpType
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.IndexRequest
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.mget.MultiGetOperation
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.StorageRefusedException
import tools.jackson.databind.node.ObjectNode

/**
 * The documents of an [ElasticsearchSnapshotStore] as its writes guard them: read in real time with the sequence
 * number and primary term a write names ([read], [readAll]), written guarded by that read ([write]), and decided again
 * when another write beat it ([decide]). A write that misses its alias [forget]s the index and is refused as missing.
 */
internal class ElasticsearchGuardedDocuments(
    private val client: ElasticsearchAsyncClient,
    private val refresh: Refresh,
    private val forget: (String) -> Unit,
) {
    /**
     * Reads the document [id] of [index] in real time, lets [decide] choose, and writes what it chose guarded by the
     * read ([Stored.seqNo]); a write another one beat is read and decided again. The decision's result.
     */
    suspend fun decide(
        index: String,
        id: String,
        refresh: Refresh = this.refresh,
        decide: (Stored?) -> Decision,
    ): Boolean {
        repeat(ElasticsearchSnapshotStore.MAX_ATTEMPTS) {
            val stored = read(index, id)
            when (val decision = decide(stored)) {
                is Decision.Keep -> return decision.result
                is Decision.Write -> if (write(index, id, decision.document, stored, refresh)) return decision.result
            }
        }
        throw IllegalStateException(
            "The document [$id] of [$index] kept changing over ${ElasticsearchSnapshotStore.MAX_ATTEMPTS} attempts to write it."
        )
    }

    suspend fun read(index: String, id: String): Stored? = whenShardReady { readNow(index, id) }

    private suspend fun readNow(index: String, id: String): Stored? {
        val response = try {
            client.get(
                GetRequest.of { it.index(index).id(id).realtime(true) },
                ObjectNode::class.java
            ).awaitElasticsearch()
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) return null
            throw failure
        }
        if (!response.found()) return null
        return Stored(
            checkNotNull(response.source()),
            checkNotNull(response.seqNo()),
            checkNotNull(response.primaryTerm())
        )
    }

    /** Writes [document] in place of [stored], or creates it when [stored] is null; false when another write beat it. */
    suspend fun write(
        index: String,
        id: String,
        document: ObjectNode,
        stored: Stored?,
        refresh: Refresh = this.refresh,
    ): Boolean = whenShardReady { writeNow(index, id, document, stored, refresh) }

    private suspend fun writeNow(
        index: String,
        id: String,
        document: ObjectNode,
        stored: Stored?,
        refresh: Refresh,
    ): Boolean {
        val request = IndexRequest.of<ObjectNode> { request ->
            request.index(index).requireAlias(true).id(id).document(document).refresh(refresh)
            if (stored == null) {
                request.opType(OpType.Create)
            } else {
                request.ifSeqNo(stored.seqNo).ifPrimaryTerm(stored.primaryTerm)
            }
            request
        }
        return try {
            client.index(request).awaitElasticsearch()
            true
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.CONFLICT)) {
                return false
            }
            throw when {
                ElasticsearchFailures.isIndexNotFound(failure) -> {
                    forget(index)
                    MissingAliasException(index)
                }
                // A document Elasticsearch cannot take (a field name it refuses, say) is refused as a value.
                ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.BAD_REQUEST) ->
                    StorageRefusedException("Elasticsearch refused the document [$id] of [$index].", failure)
                else -> failure
            }
        }
    }

    /**
     * Reads [docs] (pairs of index alias and document id) in real time with one multi-index `_mget` request, optionally
     * limiting `_source` to [sourceIncludes]; a document the request could not read is read alone.
     */
    suspend fun readAll(
        docs: List<Pair<String, String>>,
        sourceIncludes: List<String>? = null,
    ): List<Stored?> {
        val request = MgetRequest.of { req ->
            req.realtime(true)
                .docs(docs.map { (index, id) -> MultiGetOperation.of { it.index(index).id(id) } })
            sourceIncludes?.let(req::sourceIncludes)
            req
        }
        val items = whenShardReady { client.mget(request, ObjectNode::class.java).awaitElasticsearch() }.docs()
        return items.mapIndexed { at, item ->
            if (item.isResult) {
                val result = item.result()
                if (result.found()) {
                    Stored(
                        checkNotNull(result.source()),
                        checkNotNull(result.seqNo()),
                        checkNotNull(result.primaryTerm()),
                    )
                } else {
                    null
                }
            } else {
                val (index, id) = docs[at]
                read(index, id)
            }
        }
    }
}

/** A document as read: its source and the sequence number and primary term a guarded write of it names. */
internal class Stored(val source: ObjectNode, val seqNo: Long, val primaryTerm: Long)

/** What a write decides over the stored document: [Write] a document, or [Keep] the stored one; each its result. */
internal sealed interface Decision {
    val result: Boolean

    class Write(val document: ObjectNode, override val result: Boolean) : Decision

    class Keep(override val result: Boolean) : Decision
}
