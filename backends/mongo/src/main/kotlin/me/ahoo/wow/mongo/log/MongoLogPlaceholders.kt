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
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.client.model.Filters
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.client.model.Projections
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_CLOSED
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The placeholders of a context's log on MongoDB: a document at each sequence no stream took, so the tail never waits
 * on one. The appends write them for the sequences their streams did not take ([MongoLogAppender]); the tail for the
 * ones it resolves ([MongoSequencer.resolve]): a block's remainder closed, a sequence filled, a block sealed. When a
 * seal's placeholder is final, [MongoTailReads.read] says; the others are final at once.
 *
 * **What settles a sequence** (#6745): this node's own write of it, acknowledged by a majority
 * without a write concern error, or a majority read that finds a stream or a placeholder at its position after a
 * duplicate key. A duplicate key alone says what the primary that answered holds, which a failover may roll back: a
 * sequence settled on it, and then emptied, would stall every tail of the partition for good, no block holding it.
 * One that a majority read does not find is left unfilled, and the tail fills it again after its grace, until it lands
 * or the document reaches the majority. A seal whose write was not acknowledged, or whose duplicates a majority does
 * not hold, keeps its block listed, and the tail seals it again.
 *
 * **A collection the store's account may not insert into** (#7598): a placeholder it refuses for that goes into
 * another collection the log knows, which the tails read as well, when no stream can land at its sequence: a closing,
 * whose sequences were never given out, and a stream's sequence on two grounds ([stays]), the server's bound on the
 * insert's attempts, past which none can still apply, and a read that finds nothing at the position; the stream's
 * outcome, refused or unknown, is no ground. There the placeholder only lets the tails pass; in its own collection it
 * also takes the position, so a stream that lands late meets a duplicate key. So a placeholder that does not move is
 * left to the tail, which waits at it, as is any placeholder no other collection takes. An append moves none, its
 * round trips staying as they are: it leaves them to the tail, which moves them once its append's timeout has passed
 * since the refusal. A seal (including of an abandoned block) must reach every collection its block names, so a missing
 * insert grant keeps the block listed until granted. Each refusal warns, naming the collection and grant.
 *
 * **Under `ddl: none`** (#7545, #8067) a placeholder goes only into a collection that exists with its unique keys: an
 * insert would create a missing one with the `_id` index alone. A fill's and a group's go into their stream's
 * collection, which its append made sure of, or one a move chose; a closing into the collection its block was
 * reserved for, and [close] checks it again; a seal's are refused before they are written ([MongoMissingSequences]);
 * a move passes over a collection that may not take one ([candidates]).
 */
internal class MongoLogPlaceholders(
    private val sequencer: MongoSequencer,
    private val collections: MongoLogCollections,
) {
    /**
     * When this log last warned of each collection that refused a placeholder for want of a grant ([refused]), or that
     * under `ddl: none` may not take one ([unchecked]).
     */
    private val refusedWarned = ConcurrentHashMap<String, TimeMark>()

    /**
     * Writes a placeholder at each of [gaps] in [collection] with one unordered `insertMany`, and settles each that is
     * settled: written and acknowledged, or held by a majority after a duplicate key (a stream that landed there first).
     * The others are left to the tail, as [fill] leaves one. An append writes them within its bound ([deadline]). A
     * collection that refuses them for want of a grant leaves them all to the tail, whose [fill] moves those it may.
     */
    fun fillAll(collection: AggregateCollection, gaps: List<Gap>, deadline: AppendDeadline?) {
        if (gaps.size == 1) {
            return gaps.single().let { fill(collection, it.partition, it.sequence, it.reason, deadline) }
        }
        val unwritten = try {
            fillAllIn(collection, gaps, deadline)
        } catch (refusal: MongoException) {
            later(collection, refusal, "the placeholders at ${positions(gaps.map { it.id })}")
            gaps.indices.toSet()
        }
        gaps.forEachIndexed { at, gap ->
            if (at in unwritten) {
                sequencer.unfilled(gap.partition, gap.sequence, collection.name, gap.reason)
            } else {
                sequencer.settle(gap.partition, gap.sequence)
            }
        }
    }

    /** [fillAll] in [collection]: the indices of [gaps] not settled there. A refusal for a grant is thrown. */
    private fun fillAllIn(collection: AggregateCollection, gaps: List<Gap>, deadline: AppendDeadline?): Set<Int> =
        try {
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
        } catch (failure: MongoException) {
            if (failure.isUnauthorized()) throw failure
            // Each sequence is left to the tail, which fills it again.
            gaps.indices.toSet()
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

    /**
     * Writes a placeholder at [sequence] of [partition] in [collection] and settles the sequence when it is settled:
     * written and acknowledged, or, after a duplicate key, held by a majority ([settleIfHeld]). A placeholder that
     * cannot be written now is left to the tail. An append writes it within its bound ([deadline]), the tail without
     * one. A collection that refuses it for want of a grant has it written into another ([elsewhere]) by the tail, for
     * a sequence left unfilled first [since], when no stream can land at it ([stays]); else, and within an append, it
     * is left to the tail.
     */
    fun fill(
        collection: AggregateCollection,
        partition: Int,
        sequence: Long,
        reason: String,
        deadline: AppendDeadline?,
        since: TimeMark? = null,
    ) {
        try {
            fillIn(collection, partition, sequence, reason, deadline)
        } catch (refusal: MongoException) {
            val what = "the placeholder at ${positions(listOf(positionId(partition, sequence)))}"
            val staying = if (deadline == null) stays(collection, partition, sequence, since) else null
            when {
                deadline != null -> later(collection, refusal, what)
                // A wait that only lasts until the append's timeout has its own warning: it hides no lasting one.
                staying != null ->
                    waits(collection, refusal, what, staying, if (staying == APPLYING) APPLIES else WAITS)
                else -> return elsewhere(
                    collection,
                    { kind, consequence -> refused(collection, refusal, kind, consequence) },
                    { what },
                    { sequencer.unfilled(partition, sequence, collection.name, reason) },
                ) { fillIn(it, partition, sequence, reason, deadline, recordUnfilled = false) }
            }
            sequencer.unfilled(partition, sequence, collection.name, reason)
        }
    }

    /**
     * [fill] in [collection]: returns whether the sequence settled there (written and acknowledged, or held by a
     * majority after a duplicate key). When it did not settle and [recordUnfilled] is true, marks the sequence
     * unfilled under [collection]'s name; a candidate tried by [elsewhere] passes `false` so remaining candidates are
     * tried before falling back to the original collection (#8077). A refusal for a grant is thrown.
     */
    private fun fillIn(
        collection: AggregateCollection,
        partition: Int,
        sequence: Long,
        reason: String,
        deadline: AppendDeadline?,
        recordUnfilled: Boolean = true,
    ): Boolean {
        try {
            collection.writes(deadline).insertOne(placeholder(partition, sequence, reason))
        } catch (failure: MongoException) {
            return when {
                failure.isDuplicateKey() -> settleIfHeld(
                    collection,
                    partition,
                    sequence,
                    deadline,
                    reason,
                    recordUnfilled,
                )
                failure.isUnauthorized() -> throw failure
                else -> {
                    if (recordUnfilled) sequencer.unfilled(partition, sequence, collection.name, reason)
                    false
                }
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever else failed, the placeholder is left to the tail (#6747).
            failure: RuntimeException,
        ) {
            unexpected(failure) {
                "The placeholder at ${positions(listOf(positionId(partition, sequence)))} in ${collection.name} " +
                    "failed with an error that is not MongoDB's; it is left to the tail, which fills it again after " +
                    "its grace."
            }
            if (recordUnfilled) sequencer.unfilled(partition, sequence, collection.name, reason)
            return false
        }
        sequencer.settle(partition, sequence)
        return true
    }

    /**
     * Settles [sequence] of [partition] in [collection] after a duplicate key when a majority holds a stream or
     * placeholder there, else leaves it unfilled for the tail to fill again with [reason] (#6745).
     */
    private fun settleIfHeld(
        collection: AggregateCollection,
        partition: Int,
        sequence: Long,
        deadline: AppendDeadline?,
        reason: String,
        recordUnfilled: Boolean,
    ): Boolean {
        if (positionId(partition, sequence) in held(collection, listOf(positionId(partition, sequence)), deadline)) {
            sequencer.settle(partition, sequence)
            return true
        }
        if (recordUnfilled) {
            sequencer.unfilled(partition, sequence, collection.name, reason)
        }
        return false
    }

    /**
     * Writes [closing], a block's unused remainder, as one range placeholder, and settles it: written and
     * acknowledged, or, after a duplicate key at its first sequence, every sequence of it held by a majority (an
     * earlier closing of it, or a seal). A closing that is not settled is left to the tail, which closes the block
     * again ([MongoSequencer.resolve]). An append writes it within its bound ([deadline]), the tail and a hand-off
     * without one. A collection that refuses it for want of a grant has it written into another ([elsewhere]), its
     * sequences never given out, by the tail, a hand-off and a block another node overtook; an append leaves it to the
     * tail.
     *
     * Under `ddl: none` it goes only into a collection that exists with its unique keys
     * ([MongoLogCollections.insertRefusal]), since its insert would create a missing one without them (#8067): one that
     * does not is passed over as one that refuses the grant is, with a warning naming it. The collection a closing
     * names is the one its block was reserved for, which this process made sure of, so the check reads a set and
     * passes; it is made here so that no closing written creates a collection, whoever made the closing.
     */
    fun close(closing: MongoSequencer.Closing, deadline: AppendDeadline?) {
        val collection = collections.named(closing.collection)
        val what = { "the closing of partition ${closing.partition}, sequences ${closing.from}..${closing.to}" }
        var abandoned = false
        val write: (AggregateCollection) -> Boolean = { closeIn(it, closing, deadline) { abandoned = true } }
        collections.insertRefusal(collection.name)?.let { refusal ->
            val warn = { kind: String, consequence: () -> String -> unchecked(collection, refusal, kind, consequence) }
            if (deadline != null) {
                return warn(LATER) {
                    "${what()} is left to the tail, which closes the block again after its grace, into another " +
                        "collection that may take it"
                }
            }
            return elsewhere(collection, warn, what, {}, { abandoned }, write)
        }
        try {
            closeIn(collection, closing, deadline)
        } catch (refusal: MongoException) {
            if (deadline != null) return later(collection, refusal, "the closing of partition ${closing.partition}")
            val warn = { kind: String, consequence: () -> String -> refused(collection, refusal, kind, consequence) }
            elsewhere(collection, warn, what, {}, { abandoned }, write)
        }
    }

    /** [close] in [collection]: returns whether settled; calls [onAbandoned] when a partial seal hands it over. */
    private fun closeIn(
        collection: AggregateCollection,
        closing: MongoSequencer.Closing,
        deadline: AppendDeadline?,
        onAbandoned: () -> Unit = {},
    ): Boolean {
        val placeholder = placeholder(closing.partition, closing.from, GAP_CLOSED).append(GAP_TO, closing.to)
        try {
            collection.writes(deadline).insertOne(placeholder)
        } catch (failure: MongoException) {
            if (failure.isUnauthorized()) throw failure
            if (!failure.isDuplicateKey()) return false
            val held = heldOf(collection, closing, deadline)
            if (!covers(held, closing)) {
                if (held.isNotEmpty()) {
                    sequencer.abandon(closing.partition, closing.from)
                    onAbandoned()
                }
                return false
            }
        }
        sequencer.settle(closing)
        return true
    }

    /**
     * Seals [block], another node's or one this node no longer holds: a placeholder at each of its sequences, the
     * whole block, in each collection it may write, so a write of that node still to come meets a taken position; then
     * takes it out of the counter's list, once every collection holds every sequence: its placeholders acknowledged,
     * those that met a duplicate key held by a majority (#7597). The whole block, not the sequences from the one a
     * tail waits at: an earlier one a seal stopped before reaching every collection would otherwise leave the list
     * unsealed somewhere, and its seal's placeholder elsewhere final. A seal not acknowledged (a write concern error)
     * or not held keeps the block listed, so the tail seals it again (#6745).
     */
    fun seal(partition: Int, block: MongoSequencer.OpenBlock) {
        if (sealCollections(partition, block)) sequencer.remove(partition, block)
    }

    /**
     * Writes the seal's placeholders across every sequence of [block] in every collection [block] names; returns true
     * only once every collection holds every sequence (acknowledged by a majority, or held by one after duplicates).
     */
    internal fun sealCollections(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        val ids = (block.from..block.to).map { positionId(partition, it) }
        val sealed =
            block.collections.map { name -> sealIn(collections.named(name), partition, block.from, block.to, ids) }
        return sealed.all { it }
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
            if (failure.writeErrors.any { it.category != ErrorCategory.DUPLICATE_KEY }) throw failure
            val duplicates = failure.writeErrors.map { ids[it.index] }
            failure.writeConcernError == null && held(collection, duplicates, deadline = null).size == duplicates.size
        } catch (failure: MongoException) {
            if (!failure.isUnauthorized()) throw failure
            // A seal must reach every collection the block names: the block stays listed, and the tail seals it again.
            refused(collection, failure, SEALS) {
                "the seal of partition $partition, sequences $from..$to, cannot reach it: the block stays listed, " +
                    "and every tail of the partition waits at it until the grant is given"
            }
            false
        }

    /** The documents a majority holds in [collection] across [closing]'s range; empty when the read fails. */
    private fun heldOf(
        collection: AggregateCollection,
        closing: MongoSequencer.Closing,
        deadline: AppendDeadline?,
    ): List<Document> = try {
        collection.confirms(deadline).find(
            Filters.and(
                Filters.eq(PARTITION, closing.partition),
                Filters.gte(ID, positionId(closing.partition, closing.from)),
                Filters.lte(ID, positionId(closing.partition, closing.to)),
            ),
        ).projection(Projections.include(ID, GAP_TO)).toList()
    } catch (_: MongoException) {
        emptyList()
    }

    /** Whether [found] covers every sequence of [closing]: one range placeholder from its first, or each sequence. */
    private fun covers(found: List<Document>, closing: MongoSequencer.Closing): Boolean {
        val first = positionId(closing.partition, closing.from)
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
     * [write] of a placeholder that [collection] may not take, run in the first other collection that settles it, in
     * the order the log knows them ([candidates]): one that refused it for want of a grant (#7598), or, under
     * `ddl: none`, one that does not exist with its unique keys (#8067). The tails read every collection the log
     * knows, and the caller has made sure no stream can land at its sequences. [write] returns whether the placeholder
     * settled in that candidate, or throws a refusal for a grant ([fillIn], [closeIn]); a candidate that refuses it or
     * fails to settle it (write concern error, timeout, uncovered duplicate) is passed over so remaining candidates are
     * tried (#8077). Warns through [warn] only once a candidate settled [what]; calls [refused] and warns when no
     * candidate settled it, leaving it to the tail.
     */
    @Suppress("LongParameterList")
    private fun elsewhere(
        collection: AggregateCollection,
        warn: (kind: String, consequence: () -> String) -> Unit,
        what: () -> String,
        refused: () -> Unit,
        stopped: () -> Boolean = { false },
        write: (AggregateCollection) -> Boolean,
    ) {
        for (other in candidates(collection)) {
            val settled = try {
                write(other)
            } catch (_: MongoException) {
                continue
            }
            if (stopped()) return
            if (!settled) continue
            warn(MOVES) { "${what()} is sent to ${other.name} instead, which the tails read as well" }
            return
        }
        warn(NONE_TOOK) {
            "no other log collection took ${what()}, which is left to the tail, to be written again after its grace"
        }
        refused()
    }

    /**
     * Why the placeholder at [sequence] of [partition], which [collection] refused for want of a grant, stays there for
     * the tail, which waits at it; null when it may go into another collection. It moves on two grounds. The server's
     * bound: each attempt of the stream's insert carried what was left of its append's timeout as its `maxTimeMS`,
     * which the server enforces where it can interrupt the write, so once that timeout has passed since the sequence
     * was first left unfilled ([since]), no attempt can still apply: a bound as good as the server keeps it. The read:
     * [collection] holds nothing at the position, read on its primary as it stands there (`local`), bounded by the
     * store's operation timeout inherited from `MongoDatabases.of` on [AggregateCollection.log] (the same bound
     * [confirms] carries without an append deadline, #8077), so no attempt was applied before the bound either. A read
     * that fails moves nothing.
     */
    private fun stays(
        collection: AggregateCollection,
        partition: Int,
        sequence: Long,
        since: TimeMark?,
    ): String? {
        if (since == null || since.elapsedNow() < collections.appendMillis.milliseconds) {
            return APPLYING
        }
        val id = positionId(partition, sequence)
        val found = try {
            collection.log.withReadConcern(ReadConcern.LOCAL).withReadPreference(ReadPreference.primary())
                .find(Filters.and(Filters.eq(PARTITION, partition), Filters.eq(ID, id)))
                .projection(Projections.include(ID))
                .first()
        } catch (
            @Suppress("TooGenericExceptionCaught") // A read that fails, whatever the failure, moves nothing.
            failure: RuntimeException,
        ) {
            unexpected(failure) {
                "The read of ${positions(listOf(id))} in ${collection.name} failed with an error that is not " +
                    "MongoDB's; its placeholder stays there for the tail."
            }
            return "the read of the collection at it failed"
        }
        return found?.let { "the collection holds a document at it" }
    }

    /**
     * Warns that [collection] refused [what] for want of a grant ([refusal]), which stays there for the tail, which
     * waits at it, [because] a stream may still land there or that could not be told, under [kind].
     */
    private fun waits(
        collection: AggregateCollection,
        refusal: MongoException,
        what: String,
        because: String,
        kind: String,
    ) =
        refused(collection, refusal, kind) {
            "$what is left to the tail, which waits at it while a stream may still land there: $because"
        }

    /**
     * Warns that [collection] refused [what] within an append ([refusal]): the tail writes it again after its grace,
     * elsewhere once no stream can land there.
     */
    private fun later(collection: AggregateCollection, refusal: MongoException, what: String) =
        refused(collection, refusal, LATER) {
            "$what is left to the tail, which writes it again after its grace, and into another collection only " +
                "where no stream can still land there"
        }

    /**
     * The collections other than [collection] that this log knows and a placeholder may go into, in the order it
     * knows them: under `ddl: none`, only one that exists with its unique keys, since an insert would create a missing
     * one without them (#7545).
     */
    private fun candidates(collection: AggregateCollection): Sequence<AggregateCollection> =
        collections.known().asSequence().filter { it.name != collection.name && collections.mayInsert(it.name) }

    /**
     * Warns that the server refused a placeholder in [collection] for want of a grant ([failure]), and
     * [consequence]: at most once every [REFUSED_REPEAT] a collection and [kind], since the tail meets the refusal
     * again at each grace.
     */
    private fun refused(
        collection: AggregateCollection,
        failure: MongoException,
        kind: String,
        consequence: () -> String,
    ) {
        val name = collection.name
        warnOnce("$name $kind") {
            "The store's account may not insert into the log collection $name " +
                "(${MongoFailures.summaryOf(failure)}): " +
                "${consequence()}. Grant the store's account insert on $name."
        }
    }

    /**
     * Warns that under `ddl: none` a placeholder may not go into [collection], which does not exist, lacks a unique
     * key, or whose keys could not be checked ([refusal], [MongoLogCollections.insertRefusal]), and [consequence]: at
     * most once every [REFUSED_REPEAT] a collection and [kind], apart from the grant's warnings.
     */
    private fun unchecked(collection: AggregateCollection, refusal: String, kind: String, consequence: () -> String) {
        val name = collection.name
        warnOnce("$name $UNCHECKED $kind") {
            "A placeholder may not go into the log collection $name under ddl none, which takes one only once it " +
                "exists with its unique keys: ${consequence()}. $refusal"
        }
    }

    /** Logs [message] as a warning unless one of [key] was logged within [REFUSED_REPEAT]. */
    private fun warnOnce(key: String, message: () -> String) {
        if (refusedWarned[key]?.let { it.elapsedNow() < REFUSED_REPEAT } == true) return
        refusedWarned[key] = TimeSource.Monotonic.markNow()
        logger.warn { message() }
    }

    /** Whether the server refused this write for want of a grant. */
    private fun MongoException.isUnauthorized(): Boolean = code == MongoFailures.UNAUTHORIZED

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

    private companion object {
        /**
         * How long a warning of a collection that refused a placeholder holds, for want of a grant ([refused]) or under
         * `ddl: none` ([unchecked]): a minute.
         */
        val REFUSED_REPEAT = 1.minutes

        /** The kinds of warning [refused] and [unchecked] give, each with its own minute: one never hides another. */
        const val MOVES = "moves"
        const val NONE_TOOK = "none-took"
        const val WAITS = "waits"
        const val LATER = "later"
        const val SEALS = "seals"
        const val APPLIES = "applies"

        /** The prefix of the keys of [unchecked]'s warnings: a collection under `ddl: none` without its keys. */
        const val UNCHECKED = "unchecked"

        /** Why a placeholder waits only until its append's timeout has passed ([stays]). */
        const val APPLYING = "its stream's append may still be applying an attempt"
    }

    /** A sequence of [partition] that holds no stream, and why. */
    class Gap(val partition: Int, val sequence: Long, val reason: String) {
        /** Its position's `_id`. */
        val id: Long get() = positionId(partition, sequence)
    }
}

// The log's category, which the placeholders' lines keep.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)
