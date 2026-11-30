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

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoException
import com.mongodb.client.model.Filters
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.client.model.Projections
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_CLOSED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_NODE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.MAX_SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE_BITS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.Document
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The placeholders of a context's log on MongoDB: a document at each sequence no stream took, so the tail never waits
 * on one. The appends write them for the sequences their streams did not take ([MongoLogAppender]); the tail for the
 * ones it resolves ([MongoSequencer.resolve]): a block's remainder closed, a sequence filled, a block sealed.
 *
 * **What settles a sequence** (#6745): this node's own write of it, acknowledged by a majority
 * without a write concern error, or a majority read that finds a stream or a placeholder at its position after a
 * duplicate key. A duplicate key alone says what the primary that answered holds, which a failover may roll back: a
 * sequence settled on it, and then emptied, would stall every tail of the partition for good, no block holding it.
 * One that a majority read does not find is left unfilled, and the tail fills it again after its grace, until it lands
 * or the document reaches the majority. A seal whose write was not acknowledged, or whose duplicates a majority does
 * not hold, keeps its block listed, and the tail seals it again.
 */
internal class MongoLogPlaceholders(
    private val sequencer: MongoSequencer,
    private val collections: MongoLogCollections,
) {
    /** When this log last warned of each collection that refused a placeholder, a closing or a seal. */
    private val refusedWarned = ConcurrentHashMap<String, TimeMark>()

    /**
     * Writes a placeholder at each of [gaps] in [collection] with one unordered `insertMany`, and settles each that is
     * settled: written and acknowledged, or held by a majority after a duplicate key (a stream that landed there first).
     * The others are left to the tail, as [fill] leaves one. An append writes them within its bound ([deadline]).
     */
    fun fillAll(collection: AggregateCollection, gaps: List<Gap>, deadline: AppendDeadline?) {
        if (gaps.size == 1) {
            return gaps.single().let { fill(collection, it.partition, it.sequence, it.reason, deadline) }
        }
        val unwritten: Set<Int> = try {
            collection.writes(deadline).insertMany(
                gaps.map { placeholder(it.partition, it.sequence, it.reason) },
                InsertManyOptions().ordered(false),
            )
            emptySet()
        } catch (bulk: MongoBulkWriteException) {
            // A write concern that failed leaves every placeholder unknown: filled again later, a duplicate then.
            if (bulk.writeConcernError != null) {
                gaps.indices.toSet()
            } else {
                val duplicates = bulk.writeErrors.filter { it.category == ErrorCategory.DUPLICATE_KEY }.map { it.index }
                val held = held(collection, duplicates.map { gaps[it].id }, deadline)
                bulk.writeErrors.map { it.index }.filterTo(HashSet()) { gaps[it].id !in held }
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever failed, the placeholders are left to the tail (#6747).
            failure: RuntimeException,
        ) {
            // Each sequence is left to the tail, which fills it again.
            unexpected(failure) {
                "The placeholders at ${positions(gaps.map { it.id })} in ${collection.name} failed with an error that " +
                    "is not MongoDB's; they are left to the tail, which fills them again after its grace."
            }
            gaps.indices.toSet()
        }
        gaps.forEachIndexed { at, gap ->
            if (at in unwritten) {
                sequencer.unfilled(gap.partition, gap.sequence, collection.name)
            } else {
                sequencer.settle(gap.partition, gap.sequence)
            }
        }
    }

    /**
     * Writes a placeholder at [sequence] of [partition] in [collection] and settles the sequence when it is settled:
     * written and acknowledged, or, after a duplicate key, held by a majority ([taken]). A placeholder that cannot be
     * written now is left to the tail; one the server refuses is warned of ([refused]). An append writes it within its
     * bound ([deadline]), the tail without one.
     */
    fun fill(
        collection: AggregateCollection,
        partition: Int,
        sequence: Long,
        reason: String,
        deadline: AppendDeadline?
    ) {
        if (write(collection, partition, sequence, reason, deadline) == Written.REFUSED) {
            sequencer.unfilled(partition, sequence, collection.name)
        }
    }

    /**
     * Fills [sequence] of [partition], whose stream's insert into [collection] the server refused (#7598): a write it
     * answered wrote nothing, so no stream can land there late, and the placeholder may go into any listed collection.
     * [collection] first, then each other this log knows, until one takes it; left to the tail when none does. An
     * append writes it within its bound ([deadline]).
     */
    fun fillRefused(collection: AggregateCollection, partition: Int, sequence: Long, deadline: AppendDeadline?) {
        val others = collections.known().filter { it.name != collection.name }
        val refusedEverywhere = (listOf(collection) + others).all {
            write(it, partition, sequence, GAP_FAILED, deadline) == Written.REFUSED
        }
        if (refusedEverywhere) {
            sequencer.unfilled(partition, sequence, collection.name)
        }
    }

    /**
     * Writes the placeholder at [sequence] of [partition] in [collection], and settles it ([MongoSequencer.settle])
     * when it is settled, or leaves it unfilled in [collection] when its outcome is not known: what came of it.
     */
    private fun write(
        collection: AggregateCollection,
        partition: Int,
        sequence: Long,
        reason: String,
        deadline: AppendDeadline?,
    ): Written {
        try {
            collection.writes(deadline).insertOne(placeholder(partition, sequence, reason))
        } catch (failure: MongoException) {
            when {
                failure.isDuplicateKey() -> taken(collection, partition, sequence, deadline)
                isRefusal(failure) -> {
                    val what = "the placeholder at ${positions(listOf(positionId(partition, sequence)))}"
                    refused(collection, what, failure)
                    return Written.REFUSED
                }

                else -> sequencer.unfilled(partition, sequence, collection.name)
            }
            return Written.LEFT
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever else failed, the placeholder is left to the tail (#6747).
            failure: RuntimeException,
        ) {
            unexpected(failure) {
                "The placeholder at ${positions(listOf(positionId(partition, sequence)))} in ${collection.name} " +
                    "failed with an error that is not MongoDB's; it is left to the tail, which fills it again after " +
                    "its grace."
            }
            sequencer.unfilled(partition, sequence, collection.name)
            return Written.LEFT
        }
        sequencer.settle(partition, sequence)
        return Written.SETTLED
    }

    /**
     * [sequence] of [partition], whose write in [collection] met a duplicate key at its position: settled when a
     * majority holds a stream or placeholder there, else left unfilled, for the tail to fill again. An append reads it
     * within its bound ([deadline]).
     */
    fun taken(collection: AggregateCollection, partition: Int, sequence: Long, deadline: AppendDeadline?) {
        if (positionId(partition, sequence) in held(collection, listOf(positionId(partition, sequence)), deadline)) {
            sequencer.settle(partition, sequence)
        } else {
            sequencer.unfilled(partition, sequence, collection.name)
        }
    }

    /**
     * Writes [closing], a block's unused remainder, as one range placeholder, and settles it: written and
     * acknowledged, or, after a duplicate key at its first sequence, every sequence of it held by a majority (an
     * earlier closing of it, or a seal). A closing that is not settled is left to the tail, which closes the block
     * again ([MongoSequencer.resolve]). An append writes it within its bound ([deadline]), the tail and a hand-off
     * without one.
     */
    fun close(closing: MongoSequencer.Closing, deadline: AppendDeadline?) {
        val collection = collections.named(closing.collection)
        val placeholder = placeholder(closing.partition, closing.from, GAP_CLOSED).append(GAP_TO, closing.to)
        try {
            collection.writes(deadline).insertOne(placeholder)
        } catch (failure: MongoException) {
            if (isRefusal(failure)) {
                refused(collection, "the closing at ${positions(listOf(placeholder.getLong(ID)))}", failure)
            }
            if (!failure.isDuplicateKey() || !covered(collection, closing, deadline)) return
        }
        sequencer.settle(closing)
    }

    /**
     * Seals [block] from [from], another node's or one of this node that it never knew: a placeholder at each of its
     * sequences left in each collection it may write, so a write of that node still to come meets a taken position;
     * then takes it out of the counter's list, once every collection is sealed: its placeholders acknowledged, those
     * that met a duplicate key held by a majority. A seal not acknowledged (a write concern error) or not held keeps the
     * block listed, so the tail seals it again (#6745); so does one a collection refuses, warned of ([refused]) rather
     * than thrown, which would end the tail (#7598).
     */
    fun seal(partition: Int, from: Long, block: MongoSequencer.OpenBlock) {
        val ids = (from..block.to).map { positionId(partition, it) }
        val sealed = block.collections.map { name -> sealIn(collections.named(name), partition, from, block.to, ids) }
        if (sealed.all { it }) {
            sequencer.remove(partition, block)
        }
    }

    /** Whether the placeholders of [from]..[to] in [collection], at [ids], are written and held there. */
    private fun sealIn(
        collection: AggregateCollection,
        partition: Int,
        from: Long,
        to: Long,
        ids: List<Long>
    ): Boolean =
        try {
            collection.appends
                .insertMany(
                    (from..to).map { placeholder(partition, it, GAP_SEALED) },
                    InsertManyOptions().ordered(false)
                )
            true
        } catch (failure: MongoBulkWriteException) {
            val refusal = failure.writeErrors.firstOrNull { it.category != ErrorCategory.DUPLICATE_KEY }
            if (refusal != null) {
                refused(collection, "the seal of ${positions(ids.take(1))} on", failure, refusal.message)
                false
            } else {
                val duplicates = failure.writeErrors.map { ids[it.index] }
                failure.writeConcernError == null &&
                    held(collection, duplicates, deadline = null).size == duplicates.size
            }
        } catch (failure: MongoException) {
            if (!isRefusal(failure)) throw failure
            refused(collection, "the seal of ${positions(ids.take(1))} on", failure)
            false
        }

    /**
     * Whether [failure] is the server refusing a write, which wrote nothing: not a duplicate key, not a failure of the
     * connection, and not one whose outcome is unknown.
     */
    private fun isRefusal(failure: MongoException): Boolean =
        !failure.isDuplicateKey() && !MongoFailures.isTransient(failure) && !MongoFailures.isWriteUnknown(failure)

    /**
     * Warns that [collection] refused this store's write of [what] ([failure], with [message] its own, the first
     * refusal of a bulk write): naming the grant when the store's account may not insert there, as an operator who
     * took it away or never gave it needs to read, at most once a [REFUSED_REPEAT] a collection. The tail waits at
     * the sequences meanwhile, and writes them again after its grace.
     */
    private fun refused(
        collection: AggregateCollection,
        what: String,
        failure: MongoException,
        message: String? = failure.message,
    ) {
        if (refusedWarned[collection.name]?.let { it.elapsedNow() < REFUSED_REPEAT } == true) return
        refusedWarned[collection.name] = TimeSource.Monotonic.markNow()
        val grant = failure.code == MongoFailures.UNAUTHORIZED
        logger.warn {
            if (grant) {
                "The store's account may not insert into the log collection ${collection.name} ($message): $what " +
                    "was refused, and the partition's tails wait at it. Grant the store's account insert on " +
                    "${collection.name} (Operate > MongoDB)."
            } else {
                "The log collection ${collection.name} refused $what ($message): the partition's tails wait at it, " +
                    "and write it again after their grace."
            }
        }
    }

    /** Whether every sequence of [closing] is held by a majority in [collection]: one range, or each sequence. */
    private fun covered(
        collection: AggregateCollection,
        closing: MongoSequencer.Closing,
        deadline: AppendDeadline?,
    ): Boolean {
        val first = positionId(closing.partition, closing.from)
        val found = try {
            collection.confirms(deadline).find(
                Filters.and(
                    Filters.eq(PARTITION, closing.partition),
                    Filters.gte(ID, first),
                    Filters.lte(ID, positionId(closing.partition, closing.to)),
                ),
            ).projection(Projections.include(ID, GAP_TO)).toList()
        } catch (failure: MongoException) {
            return false
        }
        return found.any { it.getLong(ID) == first && (it.getLong(GAP_TO) ?: closing.from) >= closing.to } ||
            found.size.toLong() == closing.to - closing.from + 1
    }

    /**
     * Of [ids], the positions of [collection] where a majority holds a stream or a placeholder: none when the read
     * fails, so nothing is settled on it. The filter names their partitions, the shard key of a sharded collection.
     * An append reads it within its bound ([deadline]).
     */
    private fun held(collection: AggregateCollection, ids: List<Long>, deadline: AppendDeadline?): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val partitions = ids.map { (it ushr SEQUENCE_BITS).toInt() }.distinct()
        return try {
            collection.confirms(deadline).find(Filters.and(Filters.`in`(PARTITION, partitions), Filters.`in`(ID, ids)))
                .projection(Projections.include(ID))
                .mapTo(HashSet()) { it.getLong(ID) }
        } catch (
            @Suppress("TooGenericExceptionCaught") // A read that fails, whatever the failure, settles nothing.
            failure: RuntimeException,
        ) {
            unexpected(failure) {
                "The majority read of ${positions(ids)} in ${collection.name} failed with an error that is not " +
                    "MongoDB's; it settles none of them, and the tail fills or seals them again."
            }
            emptySet()
        }
    }

    /**
     * Warns of [failure], with [message], when it is neither MongoDB's nor this node's closed client
     * ([MongoFailures.isClientClosed]), both of which leave a sequence to the tail as they should. Any other failure is
     * a defect, which the tail's own fill may meet too; without this line, the only trace would be the tail's warning
     * that it waits at the sequence, with no cause.
     */
    private fun unexpected(failure: RuntimeException, message: () -> String) {
        if (failure is MongoException || MongoFailures.isClientClosed(failure)) return
        logger.warn(failure) { message() }
    }

    /** [ids], positions of a log, as their partitions and sequences: `partition 3, sequences 5, 6`. */
    private fun positions(ids: List<Long>): String =
        ids.groupBy { (it ushr SEQUENCE_BITS).toInt() }.entries.joinToString("; ") { (partition, at) ->
            val sequences = at.map { it and MAX_SEQUENCE }
            "partition $partition, sequence${if (sequences.size == 1) "" else "s"} ${sequences.joinToString()}"
        }

    /** [AggregateCollection.appends] for one more round trip of an append within [deadline], as it is without one. */
    private fun AggregateCollection.writes(deadline: AppendDeadline?) = deadline?.of(appends) ?: appends

    /** What a majority holds of this collection, read within an append's [deadline], or as the tail reads it. */
    private fun AggregateCollection.confirms(deadline: AppendDeadline?) = deadline?.of(committed) ?: committed

    /** The placeholder document at [sequence] of [partition], written by this node for [reason]. */
    fun placeholder(partition: Int, sequence: Long, reason: String): Document =
        Document(ID, positionId(partition, sequence)).append(PARTITION, partition).append(SEQUENCE, sequence)
            .append(GAP, reason).append(GAP_NODE, sequencer.node)

    /** What came of a placeholder's write: settled, left to the tail, or refused by the server. */
    private enum class Written { SETTLED, LEFT, REFUSED }

    /** A sequence of [partition] that holds no stream, and why. */
    class Gap(val partition: Int, val sequence: Long, val reason: String) {
        /** Its position's `_id`. */
        val id: Long get() = positionId(partition, sequence)
    }
}

// The log's category, which the placeholders' lines keep.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)

/** How often a log warns again of one collection that refuses its placeholders. */
private val REFUSED_REPEAT = 1.minutes
