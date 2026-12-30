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
 * asks before it seals the block ([MongoMissingSequences], [MongoTailReads]).
 *
 * A sequence of an open block that nothing holds is nearly always a write its node abandoned, which the seal lets every
 * tail step over. A committed entry the log lost there, as an incomplete restore or a deletion by hand loses one, looks
 * the same at the sequence itself, and the seal would have every tail step over it for good without a word.
 *
 * What tells the two apart is the aggregate's next version. A version is appended only once the one before it is
 * committed, and takes a sequence after it. So a stream whose previous version the log does not hold proves that a
 * committed entry is gone from a sequence between the latest version before it that the log does hold and the stream
 * itself. When the block has a sequence nothing holds in that interval, the entry may have been there, and a seal is
 * refused.
 *
 * **What it cannot prove.** An aggregate's last version, or its only one, lost from an open block leaves nothing behind
 * it, nor does one whose next version lies more than [probeAhead] sequences past the block's end. Such a block is
 * sealed as an abandoned write's is.
 */
internal class MongoLostEntries(
    private val collections: MongoLogCollections,
    private val probeAhead: Long = PROBE_AHEAD,
) {
    /** One version of an aggregate of a collection's type. */
    private data class Version(val tenantId: String, val aggregateId: String, val number: Int) {
        val previous: Version get() = copy(number = number - 1)
    }

    /** The stream of [version] a collection holds at [sequence]. */
    private class Held(val version: Version, val sequence: Long)

    /**
     * Whether the log lost a committed entry that may have been at a sequence of [block] in [partition] which nothing
     * holds now. A seal's placeholder holds no sequence: one that stopped half done wrote it wherever it found
     * nothing, the lost entry's place included. Every other placeholder does, as its node wrote it for sequences none
     * of its appends took.
     *
     * It reads each collection [block] names by position first, from its first sequence to [probeAhead] past its
     * last, then the previous versions that read did not hold: in this order, as a writer that commits a version and
     * then the next would otherwise be met between the two, and its version taken for a lost one. Each read is a
     * majority's. A failure is thrown, never taken for "not proven": the tail asks again at its next grace.
     *
     * The caller knows every collection of [block] ([MongoLogCollections.lists]).
     */
    fun provenIn(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        val window = MongoWindow(partition, block.from - 1, minOf(MAX_SEQUENCE, block.to + probeAhead))
        val held = HashSet<Long>()
        val found = block.collections.map(collections::named).map { it to streamsOf(it, window, block, held) }
        val unheld = (block.from..block.to).filterNotTo(TreeSet<Long>()) { it in held }
        return unheld.isNotEmpty() &&
            found.any { (collection, streams) -> lostFrom(partition, collection, streams, unheld) }
    }

    /** The streams [collection] holds in [window]; every sequence of [block] it holds is added to [held]. */
    private fun streamsOf(
        collection: AggregateCollection,
        window: MongoWindow,
        block: MongoSequencer.OpenBlock,
        held: MutableSet<Long>,
    ): List<Held> {
        val streams = ArrayList<Held>()
        window.of(collection).projection(POSITION_AND_VERSION).forEachClosing { document ->
            val sequence = document.getLong(SEQUENCE)
            when (document.getString(GAP)) {
                null -> {
                    held += sequence
                    streams += Held(versionOf(document), sequence)
                }

                GAP_SEALED -> Unit
                else -> held += sequence..minOf(block.to, document.getLong(GAP_TO) ?: sequence)
            }
        }
        return streams
    }

    /**
     * Whether one of [streams], held by [collection] in [partition], follows a version the log lost that may have been
     * at one of [unheld]. A stream before the first of them proves nothing of any, so it is not looked into.
     */
    private fun lostFrom(
        partition: Int,
        collection: AggregateCollection,
        streams: List<Held>,
        unheld: NavigableSet<Long>,
    ): Boolean {
        val scanned = streams.mapTo(HashSet()) { it.version }
        return streams
            .filter { it.version.number > 1 && it.sequence > unheld.first() && it.version.previous !in scanned }
            .chunked(LOOKUP_BATCH)
            .any { batch ->
                val present = presentOf(partition, collection, batch.map { it.version.previous })
                batch.filter { it.version.previous !in present }.any { next ->
                    val before = sequenceBefore(partition, collection, next.version.previous)
                    unheld.higher(before)?.let { it < next.sequence } == true
                }
            }
    }

    /** Those of [versions] that [collection] holds in [partition], one lookup of the version key each. */
    private fun presentOf(partition: Int, collection: AggregateCollection, versions: List<Version>): Set<Version> =
        collection.committed
            .find(Filters.or(versions.map { Filters.and(aggregateOf(partition, it), Filters.eq(VERSION, it.number)) }))
            .projection(POSITION_AND_VERSION)
            .mapClosing(::versionOf)
            .toSet()

    /** The sequence of the latest version before [lost] that [collection] still holds in [partition], 0 for none. */
    private fun sequenceBefore(partition: Int, collection: AggregateCollection, lost: Version): Long =
        if (lost.number == 1) {
            0L
        } else {
            collection.committed
                .find(
                    Filters.and(
                        aggregateOf(partition, lost),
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

    /** The streams of [version]'s aggregate: by the partition first, the shard key, so a mongos asks one shard. */
    private fun aggregateOf(partition: Int, version: Version): Bson = Filters.and(
        Filters.eq(PARTITION, partition),
        Filters.eq(AGGREGATE_ID, version.aggregateId),
        Filters.eq(TENANT_ID, version.tenantId),
    )

    private fun versionOf(document: Document): Version =
        Version(document.getString(TENANT_ID), document.getString(AGGREGATE_ID), document.getInteger(VERSION))

    internal companion object {
        /**
         * How far past an open block's last sequence a lost entry's next version is looked for: a few of the blocks an
         * aggregate in use goes on into, and a bound on what one probe reads.
         */
        const val PROBE_AHEAD = 1_024L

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
