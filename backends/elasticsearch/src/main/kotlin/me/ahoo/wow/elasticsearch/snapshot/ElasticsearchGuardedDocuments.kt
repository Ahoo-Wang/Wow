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
import co.elastic.clients.elasticsearch._types.Result
import co.elastic.clients.elasticsearch.core.DeleteRequest
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.IndexRequest
import co.elastic.clients.elasticsearch.core.MgetRequest
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.StorageRefusedException
import tools.jackson.databind.node.ObjectNode

/**
 * The documents of an [ElasticsearchSnapshotStore] as its writes guard them: read in real time with the sequence
 * number and primary term a write names ([read], [readAll]), written or deleted guarded by that read ([write],
 * [delete]), and decided again when another write beat it ([decide]). A write that misses its alias [forget]s the index
 * and is refused as missing.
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
    suspend fun <T> decide(
        index: String,
        id: String,
        refresh: Refresh = this.refresh,
        decide: (Stored?) -> Decision<T>,
    ): T {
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

    suspend fun read(index: String, id: String, sourceIncludes: List<String>? = null): Stored? =
        whenShardReady { readNow(index, id, sourceIncludes) }

    private suspend fun readNow(index: String, id: String, sourceIncludes: List<String>?): Stored? {
        val response = try {
            client.get(
                GetRequest.of { req ->
                    req.index(index).id(id).realtime(true)
                    sourceIncludes?.let { req.sourceIncludes(it) }
                    req
                },
                ObjectNode::class.java,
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
     * Deletes the document [id] of [index], guarded by [stored], the read it was decided on; false when another write
     * beat it, a delete among them. A missing index is refused as [write] refuses it.
     */
    suspend fun delete(
        index: String,
        id: String,
        stored: Stored,
        refresh: Refresh = this.refresh,
    ): Boolean = whenShardReady { deleteNow(index, id, stored, refresh) }

    private suspend fun deleteNow(index: String, id: String, stored: Stored, refresh: Refresh): Boolean {
        val request = DeleteRequest.of {
            it.index(index).id(id).ifSeqNo(stored.seqNo).ifPrimaryTerm(stored.primaryTerm).refresh(refresh)
        }
        return try {
            client.delete(request).awaitElasticsearch().result() == Result.Deleted
        } catch (failure: ElasticsearchException) {
            when {
                ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.CONFLICT) -> false
                // Before the status alone: a missing index and a missing document both answer 404.
                ElasticsearchFailures.isIndexNotFound(failure) -> {
                    forget(index)
                    throw MissingAliasException(index)
                }
                ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.NOT_FOUND) -> false
                else -> throw failure
            }
        }
    }

    /**
     * Reads the documents [ids] of [index] in real time in batched `_mget` requests (chunked to [maxIds] and bisected
     * when a response exceeds the client/cluster memory limit), each as [read] does: a missing index returns nulls
     * without per-document retries, and any other per-document failure falls back to [read].
     */
    suspend fun readAll(
        index: String,
        ids: List<String>,
        maxIds: Int = DEFAULT_MAX_MGET_IDS,
        sourceIncludes: List<String>? = null,
    ): List<Stored?> {
        require(maxIds >= 1) { "maxIds must be at least 1, was $maxIds." }
        if (ids.isEmpty()) return emptyList()
        if (ids.size <= maxIds) return readAllChunk(index, ids, sourceIncludes)
        val result = ArrayList<Stored?>(ids.size)
        var start = 0
        while (start < ids.size) {
            val end = minOf(start + maxIds, ids.size)
            result.addAll(readAllChunk(index, ids.subList(start, end), sourceIncludes))
            start = end
        }
        return result
    }

    private suspend fun readAllChunk(
        index: String,
        ids: List<String>,
        sourceIncludes: List<String>?,
    ): List<Stored?> {
        val request = MgetRequest.of { req ->
            req.index(index).ids(ids).realtime(true)
            sourceIncludes?.let { req.sourceIncludes(it) }
            req
        }
        val docs = try {
            whenShardReady { client.mget(request, ObjectNode::class.java).awaitElasticsearch() }.docs()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            when {
                ElasticsearchFailures.isIndexNotFound(failure) -> return List(ids.size) { null }
                ids.size > 1 && (
                    ElasticsearchFailures.isTooMuchAtOnce(failure) ||
                        ElasticsearchFailures.isContentTooLarge(failure)
                    ) -> {
                    val mid = ids.size / 2
                    return readAllChunk(index, ids.subList(0, mid), sourceIncludes) +
                        readAllChunk(index, ids.subList(mid, ids.size), sourceIncludes)
                }
                else -> throw failure
            }
        }
        check(docs.size == ids.size) {
            "Elasticsearch _mget for [$index] returned ${docs.size} items for ${ids.size} requested ids."
        }
        return docs.mapIndexed { at, item ->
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
            } else if (ElasticsearchFailures.isIndexNotFound(item.failure().error().type())) {
                null
            } else {
                read(index, ids[at], sourceIncludes)
            }
        }
    }

    internal companion object {
        /** Maximum document ids per `_mget` request before chunking into sequential batches. */
        const val DEFAULT_MAX_MGET_IDS = 1_000
    }
}

/** A document as read: its source and the sequence number and primary term a guarded write of it names. */
internal class Stored(val source: ObjectNode, val seqNo: Long, val primaryTerm: Long)

/** What a write decides over the stored document: [Write] a document, or [Keep] the stored one; each its result. */
internal sealed interface Decision<out T> {
    val result: T

    class Write<out T>(val document: ObjectNode, override val result: T) : Decision<T>

    class Keep<out T>(override val result: T) : Decision<T>
}
