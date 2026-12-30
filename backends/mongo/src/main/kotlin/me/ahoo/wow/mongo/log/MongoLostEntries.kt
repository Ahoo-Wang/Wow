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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import me.ahoo.wow.mongo.forEachClosing
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.MAX_SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.mapClosing
import org.bson.Document
import org.bson.conversions.Bson
import java.util.NavigableSet
import java.util.TreeSet

/**
 * Whether the entries the log still holds prove that it lost a committed one in an open block (#11581): what a tail
 * asks before it seals the block ([MongoMissingSequences], [MongoHalfSealedBlocks]).
 *
 * A sequence of an open block that nothing holds is nearly always a write its node abandoned, which the seal lets every
 * tail step over. A committed entry the log lost there, as an incomplete restore or a deletion by hand loses one, looks
 * the same at the sequence itself, and the seal would have every tail step over it for good without a word.
 *
 * What tells the two apart is the aggregate's next version. A version is appended only once the one before it is
 * committed, and takes a sequence after it. So a stream whose previous version the log does not hold proves that a
 * committed entry is gone from a sequence between the latest version before it that the log does hold and the stream
 * itself. When the block has a sequence nothing holds in that interval, the entry may have been there, and a seal is
 * refused. The next version may lie in any later block, so the look goes on to the partition's end.
 *
 * **What it cannot prove.** An aggregate's last version, or its only one, lost from an open block leaves nothing behind
 * it. Such a block is sealed as an abandoned write's is.
 *
 * **What it costs.** A block with nothing unheld costs one `find` for each collection it names. Any other costs one for
 * each [pageSize] documents a collection holds after the block, by position and without their events, and one for each
 * [LOOKUP_BATCH] aggregates first met there past their first version. A tail that keeps up asks a second after the
 * block stalled, with little behind it; one that comes to an abandoned block late reads the positions behind it once,
 * and the seal then takes the block off the list. At most a page, and [maxTracked] aggregates, are kept in memory.
 */
internal class MongoLostEntries(
    private val collections: MongoLogCollections,
    private val pageSize: Int = PAGE_SIZE,
    private val maxTracked: Int = MAX_TRACKED,
) {
    /** One aggregate of a collection's type. */
    private data class Aggregate(val tenantId: String, val aggregateId: String)

    /** One version of an aggregate. */
    private data class Version(val aggregate: Aggregate, val number: Int) {
        val previous: Version get() = copy(number = number - 1)
    }

    /** The stream of [version] a collection holds at [sequence]. */
    private class Held(val version: Version, val sequence: Long)

    /**
     * What a collection holds after a sequence, in sequence order: its [streams], and the sequences its placeholders
     * hold ([gaps]). [last] is where it ends, and it is [full] when the collection may hold more.
     */
    private class Page(val streams: List<Held>, val gaps: List<LongRange>, val last: Long, val full: Boolean)

    /**
     * Whether the log lost a committed entry that may have been at a sequence of [block] in [partition] which nothing
     * holds now. A seal's placeholder holds no sequence: one that stopped half done wrote it wherever it found
     * nothing, the lost entry's place included. Every other placeholder does, as its node wrote it for sequences none
     * of its appends took.
     *
     * It reads each collection [block] names by position from the block's first sequence, which says what of the block
     * nothing holds, and then, page by page to the partition's end, the previous versions the pages did not hold. Each
     * page comes before the lookup of its streams' previous versions, as a writer that commits a version and then the
     * next would otherwise be met between the two, and its version taken for a lost one. Each read is a majority's. A
     * failure is thrown, never taken for "not proven": the tail asks again at its next grace.
     *
     * The caller knows every collection of [block] ([MongoLogCollections.lists]).
     */
    fun provenIn(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        // A collection holds a sequence once, so that many documents go past the block's last sequence, by a page.
        val size = (block.to - block.from + 1).toInt() + pageSize
        val found = block.collections.map(collections::named).map { it to pageOf(partition, it, block.from - 1, size) }
        val unheld = (block.from..block.to).toCollection(TreeSet<Long>())
        found.forEach { (_, page) ->
            page.streams.forEach { unheld -= it.sequence }
            page.gaps.forEach { unheld.subSet(it.first, true, it.last, true).clear() }
        }
        return unheld.isNotEmpty() &&
            found.any { (collection, page) -> Look(partition, collection, unheld).findsLoss(page) }
    }

    /** At most [size] of what [collection] holds in [partition] after the sequence [after]. */
    private fun pageOf(partition: Int, collection: AggregateCollection, after: Long, size: Int): Page {
        val streams = ArrayList<Held>()
        val gaps = ArrayList<LongRange>()
        var last = after
        var count = 0
        MongoWindow(partition, after, MAX_SEQUENCE, size).of(collection)
            .limit(size)
            .projection(POSITION_AND_VERSION)
            .forEachClosing { document ->
                count++
                last = document.getLong(SEQUENCE)
                when (document.getString(GAP)) {
                    null -> streams += Held(versionOf(document), last)
                    GAP_SEALED -> Unit
                    else -> gaps += last..(document.getLong(GAP_TO) ?: last)
                }
            }
        return Page(streams, gaps, last, full = count == size)
    }

    /**
     * The look, through what [collection] holds in [partition], for a stream that follows a version the log lost which
     * may have been at one of [unheld].
     */
    private inner class Look(
        private val partition: Int,
        private val collection: AggregateCollection,
        private val unheld: NavigableSet<Long>,
    ) {
        /**
         * The latest version met of each aggregate, [maxTracked] of them at most: an aggregate's versions come in
         * order, so a stream one past it needs no lookup. One of an aggregate not kept is looked up.
         */
        private val met = HashMap<Aggregate, Int>()

        /** Whether [first], or a page after it, has such a stream. */
        fun findsLoss(first: Page): Boolean {
            var page = first
            while (!lossIn(page.streams)) {
                if (!page.full) return false
                page = pageOf(partition, collection, page.last, pageSize)
            }
            return true
        }

        private fun lossIn(streams: List<Held>): Boolean = streams.filter(::followsUnmet).chunked(LOOKUP_BATCH)
            .any { batch ->
                val present = present(batch.map { it.version.previous })
                batch.filter { it.version.previous !in present }.any { next ->
                    val before = sequenceBefore(next.version.previous)
                    unheld.higher(before)?.let { it < next.sequence } == true
                }
            }

        /**
         * Whether [stream]'s previous version was not met, so that it is to be looked up. A stream before the first of
         * [unheld] proves nothing of any of them, so its is not.
         */
        private fun followsUnmet(stream: Held): Boolean {
            val (aggregate, number) = stream.version
            val latest = met[aggregate]
            if (latest != null || met.size < maxTracked) met[aggregate] = number
            return number > 1 && latest != number - 1 && stream.sequence > unheld.first()
        }

        /** Those of [versions] that the collection holds, one lookup of the version key each. */
        private fun present(versions: List<Version>): Set<Version> = collection.committed
            .find(Filters.or(versions.map { Filters.and(of(it.aggregate), Filters.eq(VERSION, it.number)) }))
            .projection(POSITION_AND_VERSION)
            .mapClosing(::versionOf)
            .toSet()

        /** The sequence of the latest version before [lost] that the collection still holds, 0 for none. */
        private fun sequenceBefore(lost: Version): Long =
            if (lost.number == 1) {
                0L
            } else {
                collection.committed
                    .find(
                        Filters.and(
                            of(lost.aggregate),
                            Filters.gte(VERSION, 1),
                            Filters.lt(VERSION, lost.number),
                        ),
                    )
                    .sort(Sorts.descending(VERSION))
                    .projection(POSITION_AND_VERSION)
                    .limit(1)
                    .first()
                    ?.getLong(SEQUENCE) ?: 0L
            }

        /** The streams of [aggregate]: by the partition first, the shard key, so a mongos asks one shard. */
        private fun of(aggregate: Aggregate): Bson = Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.eq(AGGREGATE_ID, aggregate.aggregateId),
            Filters.eq(TENANT_ID, aggregate.tenantId),
        )
    }

    private fun versionOf(document: Document): Version = Version(
        Aggregate(document.getString(TENANT_ID), document.getString(AGGREGATE_ID)),
        document.getInteger(VERSION),
    )

    internal companion object {
        /** The most documents of a collection one read past an open block takes. */
        const val PAGE_SIZE = 1_024

        /** The most aggregates of a collection a look keeps the latest version of: some megabytes. */
        const val MAX_TRACKED = 10_000

        /** The most previous versions one lookup asks for. */
        const val LOOKUP_BATCH = 100

        /** Where a document is and which version it holds, without its events. */
        private val POSITION_AND_VERSION: Bson =
            Projections.include(ID, SEQUENCE, TENANT_ID, AGGREGATE_ID, VERSION, GAP, GAP_TO)

        /** What an operator is told of the open [block] of [partition] the log lost an entry in ([provenIn]). */
        fun lossOf(context: String, partition: Int, block: MongoSequencer.OpenBlock): String =
            "the log of $context has lost a committed entry in the open block ${block.from}..${block.to} of node " +
                "${block.node} on partition $partition: it holds a later version of an aggregate without the one " +
                "before it, as after an incomplete restore. The block is not sealed, as every subscription would " +
                "step over the lost entry. Stop every node and restore a complete backup; write nothing into the " +
                "log by hand (Operate > MongoDB)."
    }
}
