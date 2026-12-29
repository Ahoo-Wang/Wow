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

package me.ahoo.wow.mongo.log

import com.mongodb.ClientSessionOptions
import com.mongodb.client.ClientSession
import com.mongodb.client.model.Filters
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.LogEntry
import org.bson.conversions.Bson
import java.util.TreeMap

/**
 * Bounded `mongos` causal confirmation pass for [MongoTailReads] (#7619, #11613): when a sharded-cluster tail run
 * would step over a final seal placeholder that has no entry, confirms against the aggregate collections inside the
 * counter read's causally consistent session (`afterClusterTime` with majority) so no committed stream on a lagging
 * shard is stepped over.
 */
internal class MongoTailConfirmation(
    private val documents: MongoLogDocuments,
    private val budget: TailWindowBudget,
) {
    /**
     * Confirms any final seal placeholders in `last + 1 until next` that [found] has no stream for, updating [found]
     * with recovered entries and any byte-budget narrowing. Returns `true` when [found] changed.
     *
     * With [aggregates] named, only their collections are confirmed: a stream of another aggregate that a lagging shard
     * hides behind the placeholder is stepped over either way, so its payload is never read (#11619).
     */
    fun confirm(
        partition: Int,
        found: TailWindow,
        last: Long,
        next: Long,
        cursorBatch: Int,
        known: List<AggregateCollection>,
        session: ClientSession,
        aggregates: Set<String> = emptySet(),
    ): Boolean {
        val unconfirmed = unconfirmedSealed(found, last, next)
        if (unconfirmed.isEmpty()) {
            return false
        }
        val asked = known.filter { aggregates.isEmpty() || it.aggregate in aggregates }
        return confirmBounded(partition, unconfirmed, cursorBatch, asked, session, found)
    }

    /**
     * Confirms [unconfirmed] final seal placeholders with one `_id`-ordered causal majority `find` per collection
     * (preserving single-find confirmation cost on empty sealed blocks and [MongoShardedSealTailTest]) using a bounded
     * cursor `batchSize` (at most [TailWindowBudget.DEFAULT_INITIAL_CURSOR_BATCH]) so a lagging shard hiding large
     * streams never buffers unbounded memory even on a warm small-stream partition (#11613). Only recovered bytes
     * trigger confirmation trimming (never discarding unrelated large streams read after an empty sealed block); when
     * trimmed, narrows [found] to the highest sequence confirmed across every collection so no unconfirmed seal
     * placeholder is ever stepped over.
     */
    private fun confirmBounded(
        partition: Int,
        unconfirmed: List<Long>,
        cursorBatch: Int,
        known: List<AggregateCollection>,
        session: ClientSession,
        found: TailWindow,
    ): Boolean {
        val state = ConfirmState(
            sequences = unconfirmed.sorted(),
            batchSize = minOf(cursorBatch, TailWindowBudget.DEFAULT_INITIAL_CURSOR_BATCH).coerceAtLeast(1),
        )
        for (collection in known) {
            readConfirmCollection(partition, collection, session, state)
            if (state.entries.size >= state.sequences.size) break
        }
        val cutEnd = state.cutEnd
        if (cutEnd != null) {
            found.narrowTo(cutEnd)
            found.cutByBudget = true
        }
        if (state.entries.isNotEmpty()) {
            found.addRecovered(state.entries, state.sizes)
        }
        return state.entries.isNotEmpty() || cutEnd != null
    }

    private fun readConfirmCollection(
        partition: Int,
        collection: AggregateCollection,
        session: ClientSession,
        state: ConfirmState,
    ) {
        val filter = confirmFilter(partition, state.sequences)
        val batchSize = state.sequences.size.coerceAtMost(state.batchSize)
        collection.committed.find(session, filter)
            .hint(ID_HINT)
            .sort(ID_ASC)
            .limit(state.sequences.size)
            .batchSize(batchSize)
            .iterator()
            .use { cursor ->
                while (cursor.hasNext()) {
                    val document = cursor.next()
                    val sequence = document.getLong(SEQUENCE)
                    val cutEnd = state.cutEnd
                    if (cutEnd != null && sequence > cutEnd) break
                    val entry = documents.entryOf(collection.aggregate, document)
                    val entryBytes = TailWindowBudget.estimatedEntryBytes(entry)
                    budget.checkLargeDocument(
                        collection.name,
                        partition,
                        sequence,
                        entry.stream.events.size,
                        entryBytes,
                    )
                    state.addRecovered(sequence, entry, entryBytes)
                    state.trimToBudget(budget.byteBudget)
                    if (state.cutEnd != null && sequence >= state.cutEnd!!) break
                }
            }
    }

    /**
     * The sequences of final seal placeholders that this run (`last + 1 until next`) would step over without a stream:
     * neither an entry nor a stream not asked for, which holds its sequence already.
     */
    private fun unconfirmedSealed(found: TailWindow, last: Long, next: Long): List<Long> =
        if (found.finalSealed.isEmpty()) {
            emptyList()
        } else {
            found.finalSealed.filter {
                it in (last + 1) until next && it !in found.entries && it !in found.skipped
            }
        }

    /**
     * Filter matching only committed streams (`version` present) at [sequences] of [partition]: one `_id` range when
     * [sequences] are contiguous (a sealed block's remainder), or `$in` otherwise so entries between them are not
     * transferred again.
     */
    private fun confirmFilter(partition: Int, sequences: List<Long>): Bson {
        val min = sequences.min()
        val max = sequences.max()
        val positions = if (sequences.size.toLong() == max - min + 1) {
            Filters.and(
                Filters.gte(ID, positionId(partition, min)),
                Filters.lte(ID, positionId(partition, max)),
            )
        } else {
            Filters.`in`(ID, sequences.map { positionId(partition, it) })
        }
        return Filters.and(
            Filters.eq(PARTITION, partition),
            positions,
            Filters.exists(VERSION),
        )
    }
}

/** Mutable accumulator for one ordered, byte-budgeted `mongos` causal confirmation pass (#11613). */
private class ConfirmState(
    var sequences: List<Long>,
    val batchSize: Int,
) {
    val entries = HashMap<Long, LogEntry>()
    val sizes = TreeMap<Long, Long>()
    var bytes: Long = 0L
        private set
    var cutEnd: Long? = null
        private set

    fun addRecovered(sequence: Long, entry: LogEntry, entryBytes: Long) {
        entries[sequence] = entry
        val previous = sizes.put(sequence, entryBytes) ?: 0L
        bytes += entryBytes - previous
    }

    fun trimToBudget(byteBudget: Long) {
        if (bytes < byteBudget) return
        while (sizes.size > 1) {
            val highest = sizes.lastEntry()
            if (bytes - highest.value < byteBudget) break
            sizes.remove(highest.key)
            entries.remove(highest.key)
            bytes -= highest.value
        }
        val newCut = sizes.lastKey()
        if (cutEnd == null || newCut < cutEnd!!) {
            cutEnd = newCut
            sequences = sequences.filter { it <= newCut }
        }
    }
}

/** Causally consistent session options used on a mongos to order a confirming read after its main read (#7619). */
internal val CAUSAL_SESSION: ClientSessionOptions = ClientSessionOptions.builder().causallyConsistent(true).build()
