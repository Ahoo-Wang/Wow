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
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import tools.jackson.databind.node.ObjectNode

/**
 * Single-document and multi-type batched CAS writes for [ElasticsearchSnapshotStore]: reads only head metadata
 * ([ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS]) on the normal path, reloads full `_source` only for the rare
 * [SnapshotSaveDecision.MarkStale] case, and combines writes across aggregate types into byte-bounded `_bulk` calls.
 */
internal class ElasticsearchSnapshotWriter(
    private val client: ElasticsearchAsyncClient,
    private val documents: ElasticsearchGuardedDocuments,
    private val refresh: Refresh,
    private val maxBulkBytes: Int,
    private val forget: (String) -> Unit,
) {
    /** One distinct snapshot write in a round: its [position] in the batch, target [index], and document [id]. */
    class PendingWrite(val position: Int, val index: String, val id: String)

    private class BulkWrite(
        val pending: PendingWrite,
        val decision: Decision.Write<SnapshotSaveOutcome>,
        val stored: Stored?,
    )

    /** Saves one [snapshot] to [index] under [id], reading head fields first and full `_source` only on `MarkStale`. */
    suspend fun saveOne(index: String, id: String, snapshot: SnapshotRecord): SnapshotSaveOutcome {
        repeat(ElasticsearchSnapshotStore.MAX_ATTEMPTS) {
            val head = documents.read(index, id, sourceIncludes = ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS)
            val planned = ElasticsearchSnapshotDecisions.saveDecisionOf(snapshot, head)
            val (decision, guard) = when (planned) {
                is SnapshotSaveDecision.Keep -> return planned.outcome
                is SnapshotSaveDecision.Write -> Decision.Write(
                    ElasticsearchSnapshotDocuments.document(snapshot, planned.staleVersion),
                    planned.outcome,
                ) to head
                is SnapshotSaveDecision.MarkStale -> {
                    val full = documents.read(index, id)
                    when (val fullDecision = ElasticsearchSnapshotDecisions.saveOver(snapshot, full)) {
                        is Decision.Keep -> return fullDecision.result
                        is Decision.Write -> fullDecision to full
                    }
                }
            }
            if (documents.write(index, id, decision.document, guard)) {
                return decision.result
            }
        }
        throw IllegalStateException(
            "The document [$id] of [$index] kept changing over " +
                "${ElasticsearchSnapshotStore.MAX_ATTEMPTS} attempts to write it.",
        )
    }

    /** Saves [entries] (distinct refs of one round, possibly spanning multiple indices) into [outcomes]. */
    suspend fun saveRound(
        entries: List<PendingWrite>,
        batch: List<SnapshotRecord>,
        outcomes: Array<SnapshotSaveOutcome?>,
    ) {
        var pending = entries
        repeat(ElasticsearchSnapshotStore.MAX_ATTEMPTS) {
            val writes = ArrayList<BulkWrite>(pending.size)
            val staleMarks = LinkedHashMap<String, ArrayList<PendingWrite>>()
            pending.groupBy { it.index }.forEach { (index, items) ->
                val stored = documents.readAll(
                    index,
                    items.map { it.id },
                    sourceIncludes = ElasticsearchSnapshotDecisions.SAVE_HEAD_FIELDS,
                )
                items.forEachIndexed { at, item ->
                    val head = stored[at]
                    when (val planned = ElasticsearchSnapshotDecisions.saveDecisionOf(batch[item.position], head)) {
                        is SnapshotSaveDecision.Keep -> outcomes[item.position] = planned.outcome
                        is SnapshotSaveDecision.Write -> writes += BulkWrite(
                            item,
                            Decision.Write(
                                ElasticsearchSnapshotDocuments.document(batch[item.position], planned.staleVersion),
                                planned.outcome,
                            ),
                            head,
                        )
                        is SnapshotSaveDecision.MarkStale -> staleMarks.getOrPut(index) { ArrayList() } += item
                    }
                }
            }
            // Rare MarkStale path: reload full _source so stale_version is updated without losing stored fields.
            staleMarks.forEach { (index, items) ->
                val full = documents.readAll(index, items.map { it.id })
                items.forEachIndexed { at, item ->
                    when (val decision = ElasticsearchSnapshotDecisions.saveOver(batch[item.position], full[at])) {
                        is Decision.Keep -> outcomes[item.position] = decision.result
                        is Decision.Write -> writes += BulkWrite(item, decision, full[at])
                    }
                }
            }
            if (writes.isEmpty()) return
            val beaten = writeAll(writes, outcomes)
            if (beaten.isEmpty()) return
            pending = beaten
        }
        val names = pending.map { it.index }.distinct().joinToString()
        throw IllegalStateException(
            "The documents of [$names] kept changing over " +
                "${ElasticsearchSnapshotStore.MAX_ATTEMPTS} attempts to write them.",
        )
    }

    private suspend fun writeAll(
        writes: List<BulkWrite>,
        outcomes: Array<SnapshotSaveOutcome?>,
    ): List<PendingWrite> {
        val beaten = ArrayList<PendingWrite>()
        val multiIndex = writes.any { it.pending.index != writes.first().pending.index }
        ElasticsearchBulk.forEachBatch(
            writes,
            maxBulkBytes,
            {
                ElasticsearchBulk.entryBytes(
                    it.decision.document,
                    it.pending.id,
                    index = it.pending.index.takeIf { multiIndex },
                )
            },
        ) { chunk ->
            val singleIndex = chunk.first().pending.index.takeIf { idx -> chunk.all { it.pending.index == idx } }
            val request = BulkRequest.of { bulk ->
                singleIndex?.let { bulk.index(it) }
                bulk.requireAlias(true)
                    .refresh(refresh)
                    .operations(chunk.map { operationOf(it, includeIndex = singleIndex == null) })
            }
            val items = whenShardReady { client.bulk(request).awaitElasticsearch() }.items()
            items.forEachIndexed { at, item ->
                val write = chunk[at]
                val error = item.error()
                when {
                    error == null -> outcomes[write.pending.position] = write.decision.result
                    item.status() == ElasticsearchFailures.CONFLICT -> beaten += write.pending
                    ElasticsearchFailures.isMissingAlias(item.status(), error.type()) -> {
                        forget(write.pending.index)
                        outcomes[write.pending.position] =
                            SnapshotSaveOutcome.Failed(MissingAliasException(write.pending.index))
                    }
                    else -> outcomes[write.pending.position] = SnapshotSaveOutcome.Failed(
                        ElasticsearchFailures.itemFailure(
                            item.status(),
                            "the document [${write.pending.id}] of [${write.pending.index}]",
                            error.type(),
                        ),
                    )
                }
            }
        }
        return beaten
    }

    private fun operationOf(write: BulkWrite, includeIndex: Boolean): BulkOperation = BulkOperation.of { operation ->
        val stored = write.stored
        if (stored == null) {
            operation.create<ObjectNode> { op ->
                if (includeIndex) op.index(write.pending.index)
                op.id(write.pending.id).document(write.decision.document)
            }
        } else {
            operation.index<ObjectNode> { op ->
                if (includeIndex) op.index(write.pending.index)
                op.id(write.pending.id)
                    .document(write.decision.document)
                    .ifSeqNo(stored.seqNo)
                    .ifPrimaryTerm(stored.primaryTerm)
            }
        }
    }
}
