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

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BRANCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.Document

/**
 * The frontier of a partition ([MongoEventLog.frontier]): its head, or the sequence before the first one at or below
 * the head where a stream may still land. Sequences are given out ahead of their commits, a block at a time, so an
 * open block below the head can still take a commit: another node's, or this node's while its group commit writes one
 * collection after another (#8429).
 *
 * A sequence can take a stream only in a block the counter lists. What takes a block off the list waits until no
 * write of its node can land in it ([MongoTailReads.read], #7597). The read is capped at the counter's own sequence
 * as it read it, S, as well as at the head: a majority read of the counter may be older than the read of the head (a
 * new primary's commit point, #7619), and a block it does not list was then reserved after it, so starts above S.
 * Every block that may still take a stream at or below the cap is therefore listed. When none starts at or below the
 * cap, the cap is the frontier. Otherwise the partition is read from before the lowest of them, the way a tail reads it
 * but by position alone, [window] sequences at a time: a sequence holding a stream or a final placeholder is settled,
 * and the frontier is the one before the first that is neither, at most the cap. A collection the registry lists that
 * this log has not read yet, or a lagging shard, can only hide a document, which stops the read lower: the frontier is
 * then earlier than it could be, never later.
 */
internal class MongoFrontier(
    private val committedCounters: MongoCollection<Document>,
    private val collections: MongoLogCollections,
    private val sequencer: MongoSequencer,
    private val window: Int,
    /** Maximum `$unionWith` branches per aggregation, keeping every pipeline below MongoDB's 1,000-stage limit (#8872). */
    private val maxUnions: Int = UNIONS,
    /** The head of a partition ([MongoTailReads.headOf]): read first. */
    private val headOf: (Int) -> Long?,
) {
    fun frontierOf(partition: Int): Long {
        val head = headOf(partition) ?: return 0L
        val counter = committedCounters.find(Filters.eq(ID, partition))
            .projection(Projections.include(MongoSequencer.BLOCKS, SEQUENCE))
            .first()
        val cap = minOf(head, counter?.getLong(SEQUENCE) ?: 0L)
        val open = sequencer.openBlocks(counter).filter { it.from <= cap }
        if (open.isEmpty()) {
            return cap
        }
        var last = open.minOf { it.from } - 1
        while (last < cap) {
            val end = minOf(last + window, cap)
            val next = settledThrough(partition, last, end)
            if (next <= end) {
                return next - 1
            }
            last = next - 1
        }
        return cap
    }

    /**
     * The first sequence after [last] that the documents of `last + 1 .. end` do not settle: the counter of
     * [partition] first, then each known collection's streams and placeholders there, by position alone, in one
     * aggregation, as [MongoTailReads.read] reads a window. A seal's placeholder is not final while the counter lists
     * a block that holds it, or past the counter's own sequence ([sealing]).
     */
    private fun settledThrough(partition: Int, last: Long, end: Long): Long {
        val range = Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.gt(ID, positionId(partition, last)),
            Filters.lte(ID, positionId(partition, end)),
        )
        val position = Projections.include(SEQUENCE, GAP, GAP_TO)
        val branchStages =
            listOf(Aggregates.match(range), Aggregates.project(position), Aggregates.addFields(Field(BRANCH, 0)))
        val streams = HashSet<Long>()
        val gaps = HashMap<Long, Long>()
        val sealed = HashSet<Long>()
        var counter: Document? = null
        for ((batchIndex, batch) in collectionBatches(collections.known(), maxUnions).withIndex()) {
            settledBatch(partition, batchIndex, batch, branchStages).forEach { document ->
                val sequence = document.getLong(SEQUENCE)
                when {
                    document[BRANCH] == null -> counter = document
                    document.getString(GAP) == GAP_SEALED -> sealed += sequence
                    document.containsKey(GAP) -> gaps.merge(sequence, document.getLong(GAP_TO) ?: sequence, ::maxOf)
                    else -> streams += sequence
                }
            }
        }
        val blocks = sequencer.openBlocks(counter)
        val reserved = counter?.getLong(SEQUENCE) ?: 0L
        sealed.filterNot { blocks.sealing(it, reserved) }.forEach { gaps.merge(it, it, ::maxOf) }
        var next = last + 1
        while (true) {
            next = when {
                next in streams -> next + 1
                next in gaps -> gaps.getValue(next) + 1
                else -> return next
            }
        }
    }

    private fun settledBatch(
        partition: Int,
        batchIndex: Int,
        batch: List<AggregateCollection>,
        branchStages: List<org.bson.conversions.Bson>,
    ): Iterable<Document> = if (batchIndex == 0) {
        val pipeline = listOf(
            Aggregates.match(Filters.eq(ID, partition)),
            Aggregates.project(
                Projections.fields(Projections.excludeId(), Projections.include(MongoSequencer.BLOCKS, SEQUENCE)),
            ),
        ) + batch.map { collection -> Aggregates.unionWith(collection.name, branchStages) }
        committedCounters.aggregate(pipeline)
    } else {
        aggregateCollectionBatch(batch, baseIndex = 0) { _, _ -> branchStages }
    }
}
